package io.github.prapeller.codexacp;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class AcpRequestPricing {
    static final String PAGE = "https://developers.openai.com/api/docs/pricing";
    static final String OLLAMA_PAGE = "https://ollama.com/pricing";
    private static final Duration MAX_AGE = Duration.ofHours(1);
    private static final int MAX_BYTES = 512 * 1024;
    private static final Pattern LONG_CONTEXT = Pattern.compile(
            "use \\*\\*Short\\*\\* for requests with up to ([0-9,]+) input tokens");
    private static final Pattern MODEL = Pattern.compile("[a-z0-9][a-z0-9._-]*");
    private static final Pattern SNAPSHOT = Pattern.compile("-\\d{4}-\\d{2}-\\d{2}$");
    private static final Pattern USD = Pattern.compile("\\$[0-9]+(?:\\.[0-9]+)?");
    private static final Pattern OLLAMA_TABLE = Pattern.compile(
            "(?is)<table\\b[^>]*>\\s*<thead\\b[^>]*>(.*?)</thead>\\s*<tbody\\b[^>]*>(.*?)</tbody>");
    private static final Pattern HTML_ROW = Pattern.compile("(?is)<tr\\b[^>]*>(.*?)</tr>");
    private static final Pattern HTML_CELL = Pattern.compile("(?is)<t[dh]\\b[^>]*>(.*?)</t[dh]>");
    private static final Pattern OLLAMA_MODEL = Pattern.compile("[a-z0-9][a-z0-9._:-]*");
    private static final Pattern OLLAMA_VARIANT_RATE = Pattern.compile(
            "(?is)<div\\s+data-rate=\"base\"[^>]*>\\s*([^<]*)</div>\\s*"
                    + "(?:<div\\s+data-rate=\"peak\"[^>]*>\\s*([^<]*)</div>\\s*)?"
                    + "<div\\b[^>]*>\\s*(input|cached|output)\\s*</div>");
    private static final String OFF_PEAK = " (Off-Peak)";

    private static Catalog cached;
    private static OllamaCatalog cachedOllama;

    private AcpRequestPricing() {}

    private record Rates(BigDecimal input, BigDecimal output, BigDecimal cachedInput,
                         BigDecimal cacheWrite30m, BigDecimal cacheWrite12h) {
        BigDecimal estimate(AcpRequestUsage usage, long uncached, long writes) {
            long shortWrites = usage.cacheWrite30m() == null ? 0 : usage.cacheWrite30m();
            long longWrites = usage.cacheWrite12h() == null ? 0 : usage.cacheWrite12h();
            if (shortWrites > writes || longWrites != writes - shortWrites) return null;
            if (usage.cachedInput() > 0 && cachedInput == null
                    || shortWrites > 0 && cacheWrite30m == null || longWrites > 0 && cacheWrite12h == null) return null;
            return charge(input, uncached - writes)
                    .add(charge(cachedInput, usage.cachedInput()))
                    .add(charge(cacheWrite30m, shortWrites))
                    .add(charge(cacheWrite12h, longWrites))
                    .add(charge(output, usage.output())).movePointLeft(6);
        }

        private static BigDecimal charge(BigDecimal rate, long tokens) {
            return tokens == 0 ? BigDecimal.ZERO : rate.multiply(BigDecimal.valueOf(tokens));
        }
    }

    private record ModelRates(Rates standard, Rates longContext) {}

    record Catalog(Map<String, ModelRates> models, long shortContextLimit, Instant fetchedAt) {
        BigDecimal estimate(String model, AcpRequestUsage usage) {
            var uncached = usage.uncachedInput();
            if (uncached == null || usage.output() == null
                    || usage.cachedOutput() != null && usage.cachedOutput() > 0) return null;
            long writes = usage.cacheWrite() == null ? 0 : usage.cacheWrite();
            if (writes > uncached) return null;
            var rates = models.get(model);
            if (rates == null) rates = models.get(SNAPSHOT.matcher(model).replaceFirst(""));
            if (rates == null) return null;
            if (rates.longContext() == null) return rates.standard().estimate(usage, uncached, writes);
            if (shortContextLimit < 0) return null;
            var rate = usage.input() > shortContextLimit ? rates.longContext() : rates.standard();
            return rate.estimate(usage, uncached, writes);
        }
    }

    record Estimate(BigDecimal usd, boolean upperBound) {}

    record OllamaCatalog(Map<String, Rates> models, Map<String, Rates> offPeak, Instant fetchedAt) {
        Estimate estimate(String model, long startedAt, AcpRequestUsage usage) {
            if (usage.input() == null || usage.output() == null || startedAt <= 0
                    || usage.cachedOutput() != null && usage.cachedOutput() > 0) return null;
            String name = cloudModelName(model);
            var start = Instant.ofEpochMilli(startedAt).atOffset(ZoneOffset.UTC);
            boolean discounted = start.getDayOfWeek().getValue() >= 6 || start.getHour() < 12 || start.getHour() >= 18;
            var rate = discounted ? offPeak.getOrDefault(name, models.get(name)) : models.get(name);
            if (rate == null) return null;
            if (usage.cachedInput() != null) {
                var amount = rate.estimate(usage, usage.uncachedInput(), 0);
                return amount == null ? null : new Estimate(amount, false);
            }
            var cacheRate = rate.cachedInput();
            var maxInputRate = cacheRate == null ? rate.input() : rate.input().max(cacheRate);
            var amount = Rates.charge(maxInputRate, usage.input())
                    .add(Rates.charge(rate.output(), usage.output())).movePointLeft(6);
            return new Estimate(amount, usage.input() > 0 && cacheRate != null && cacheRate.compareTo(rate.input()) != 0);
        }
    }

    static synchronized Catalog load() throws IOException {
        if (cached != null && cached.fetchedAt().plus(MAX_AGE).isAfter(Instant.now())) return cached;
        cached = parse(fetch(PAGE + ".md", "text/markdown"));
        return cached;
    }

    static synchronized OllamaCatalog loadOllama(List<String> requestedModels) throws IOException {
        if (cachedOllama == null || !cachedOllama.fetchedAt().plus(MAX_AGE).isAfter(Instant.now())) {
            cachedOllama = readOllamaTable();
        }
        var models = new HashMap<>(cachedOllama.models());
        var offPeak = new HashMap<>(cachedOllama.offPeak());
        for (var requested : requestedModels) {
            var name = cloudModelName(requested);
            if (models.containsKey(name) || !name.contains(":") || !OLLAMA_MODEL.matcher(name).matches()) continue;
            try {
                readOllamaVariant(name, models, offPeak);
            } catch (IOException ignored) {
                // Keep the published table available if a particular model page cannot be loaded.
            }
        }
        cachedOllama = new OllamaCatalog(Map.copyOf(models), Map.copyOf(offPeak), cachedOllama.fetchedAt());
        return cachedOllama;
    }

    private static String cloudModelName(String model) {
        return model.replaceFirst("(?:-cloud|:cloud|:latest)$", "");
    }

    private static OllamaCatalog readOllamaTable() throws IOException {
        var models = new HashMap<String, Rates>();
        var offPeak = new HashMap<String, Rates>();
        var tables = OLLAMA_TABLE.matcher(fetch(OLLAMA_PAGE, "text/html"));
        while (tables.find()) {
            if (!htmlCells(tables.group(1)).equals(List.of("Model", "Input", "Cached input", "Output"))) continue;
            var rows = HTML_ROW.matcher(tables.group(2));
            while (rows.find()) {
                var cells = htmlCells(rows.group(1));
                if (cells.size() != 4) continue;
                var label = cells.getFirst();
                boolean discount = label.endsWith(OFF_PEAK);
                var name = discount ? label.substring(0, label.length() - OFF_PEAK.length()) : label;
                var input = price(cells.get(1));
                var output = price(cells.get(3));
                if (input != null && output != null && OLLAMA_MODEL.matcher(name).matches()) {
                    (discount ? offPeak : models).put(name, new Rates(input, output, price(cells.get(2)), null, null));
                }
            }
            if (!models.isEmpty()) break;
        }
        if (models.isEmpty()) throw new IOException("Ollama Cloud pricing table is unavailable");
        return new OllamaCatalog(Map.copyOf(models), Map.copyOf(offPeak), Instant.now());
    }

    private static void readOllamaVariant(String name, Map<String, Rates> models, Map<String, Rates> offPeak)
            throws IOException {
        var html = fetch("https://ollama.com/library/" + name + "-cloud", "text/html");
        var cells = OLLAMA_VARIANT_RATE.matcher(html);
        var standard = new HashMap<String, BigDecimal>();
        var discount = new HashMap<String, BigDecimal>();
        while (cells.find()) {
            standard.put(cells.group(3), price(cells.group(1).strip()));
            if (cells.group(2) != null) discount.put(cells.group(3), price(cells.group(2).strip()));
        }
        var base = ollamaRates(standard);
        if (base == null) return;
        var reduced = ollamaRates(discount);
        if (!discount.isEmpty() && reduced == null) return;
        models.put(name, base);
        if (reduced != null) offPeak.put(name, reduced);
    }

    private static Rates ollamaRates(Map<String, BigDecimal> columns) {
        var input = columns.get("input");
        var output = columns.get("output");
        return input == null || output == null ? null : new Rates(input, output, columns.get("cached"), null, null);
    }

    private static List<String> htmlCells(String row) {
        return HTML_CELL.matcher(row).results().map(cell -> cell.group(1).replaceAll("<[^>]+>", "").strip()).toList();
    }

    private static String fetch(String url, String accept) throws IOException {
        var connection = (HttpURLConnection) URI.create(url).toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(5_000);
        connection.setRequestProperty("Accept", accept);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) {
                throw new IOException("Pricing page HTTP " + connection.getResponseCode());
            }
            try (var stream = connection.getInputStream()) {
                var bytes = stream.readNBytes(MAX_BYTES + 1);
                if (bytes.length > MAX_BYTES) throw new IOException("Pricing document is too large");
                return new String(bytes, StandardCharsets.UTF_8);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static Catalog parse(String markdown) throws IOException {
        var context = LONG_CONTEXT.matcher(markdown);
        long limit = context.find() ? Long.parseLong(context.group(1).replace(",", "")) : -1;
        var models = new HashMap<String, ModelRates>();
        boolean standard = false;
        int columns = 0;
        for (String line : markdown.split("\\R")) {
            if (line.equals("### Standard pricing data")) {
                standard = true;
                continue;
            }
            if (!standard) continue;
            if (line.startsWith("#")) break;
            if (!line.startsWith("|")) {
                columns = 0;
                continue;
            }
            var cells = line.split("\\|");
            for (int i = 1; i < cells.length; i++) cells[i] = cells[i].strip();
            if (cells.length < 2) continue;
            if (cells[1].equals("Model")) {
                columns = standardColumns(cells);
                continue;
            }
            if (columns == 0 || cells.length != columns) continue;
            var name = cells[1].split("\\s+", 2)[0];
            if (!MODEL.matcher(name).matches()) continue;
            boolean longContext = columns == 12;
            var shortRates = rates(cells, 2, longContext);
            var longRates = longContext ? rates(cells, 7, true) : null;
            if (shortRates != null && (!longContext || longRates != null)) {
                models.putIfAbsent(name, new ModelRates(shortRates, longRates));
            }
        }
        if (models.isEmpty()) throw new IOException("OpenAI standard pricing table is unavailable");
        return new Catalog(Map.copyOf(models), limit, Instant.now());
    }

    private static int standardColumns(String[] cells) {
        return switch (String.join("|", cells)) {
            case "|Model|Input|Output|Cached input" -> 5;
            case "|Model|Short context input|Short context output|Short context cached input"
                    + "|Short context 30m write|Short context 12h write|Long context input|Long context output"
                    + "|Long context cached input|Long context 30m write|Long context 12h write" -> 12;
            default -> 0;
        };
    }

    private static Rates rates(String[] cells, int offset, boolean writeRates) {
        var input = price(cells[offset]);
        var output = price(cells[offset + 1]);
        if (input == null || output == null) return null;
        return new Rates(input, output, price(cells[offset + 2]),
                writeRates ? price(cells[offset + 3]) : null, writeRates ? price(cells[offset + 4]) : null);
    }

    private static BigDecimal price(String cell) {
        return USD.matcher(cell).matches() ? new BigDecimal(cell.substring(1)) : null;
    }
}
