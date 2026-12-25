#!/usr/bin/env node
import { execFile } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { createReadStream, mkdtempSync, realpathSync, rmSync, writeFileSync } from 'node:fs';
import { readFile, readdir, stat } from 'node:fs/promises';
import { createServer, request as requestHttp } from 'node:http';
import { request as requestHttps } from 'node:https';
import { createRequire, registerHooks } from 'node:module';
import { tmpdir } from 'node:os';
import { isAbsolute, join } from 'node:path';
import { createInterface } from 'node:readline';
import { json as readJson } from 'node:stream/consumers';
import { pipeline } from 'node:stream/promises';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { constants as zlibConstants, zstdDecompress } from 'node:zlib';

const launcherPath = fileURLToPath(import.meta.url);
const ollamaRoutingKey = 'codex-acp.ollamaRouting';
const jetBrainsSettingsKey = 'codex-acp.jetbrainsSettings';
const maxRecordedRequestBytes = 32 * 1024 * 1024;
const maxRecordedResponseBytes = 4 * 1024 * 1024;
const maxRecordedRequests = 100;
const decompressTraceShard = promisify(zstdDecompress);
const contextProfile = process.env.CODEX_ACP_JETBRAINS_CONTEXT
  ? JSON.parse(process.env.CODEX_ACP_JETBRAINS_CONTEXT) : null;

function tokenLimit(value) {
  return Number.isSafeInteger(value) && value > 0 ? value : null;
}

function modelContextLength(details) {
  const info = details?.model_info ?? {};
  const architecture = info['general.architecture'];
  return tokenLimit(info[architecture + '.context_length']) ??
    tokenLimit(info.context_length) ??
    tokenLimit(details?.details?.context_length) ??
    tokenLimit(details?.context_length) ??
    Object.entries(info).find(([key, value]) => key.endsWith('.context_length') && tokenLimit(value))?.[1] ??
    null;
}

function selectedMcpTools(profile) {
  const servers = new Map();
  for (const entry of profile?.mcp ?? []) {
    const [server, tool] = entry.split('/');
    if (!server) continue;
    if (!tool) {
      servers.set(server, null);
    } else if (servers.get(server) !== null) {
      if (!servers.has(server)) servers.set(server, new Set());
      servers.get(server).add(tool);
    }
  }
  return servers;
}

function capabilityOffer(profile) {
  if (!profile.offer) return '';
  const capabilities = [
    !profile.commands && 'Shell commands',
    !profile.patch && 'File edits with apply_patch',
    !profile.images && 'Read workspace images',
    !(profile.webSearch ?? profile.plugins) && 'Web search',
    !profile.plugins && 'Plugins',
    'MCP'
  ].filter(Boolean);
  return 'If a capability is necessary for the request and is unavailable, explain why. ' +
    'Then add a separate line “Request access: CAPABILITY” with CAPABILITY replaced by one of ' +
    capabilities.join(', ') + '.';
}

const permissionModes = {
  'read-only': 'Read-only (read-only sandbox)',
  'workspace-write': 'Workspace access (workspace-write sandbox with user review)',
  'agent': 'Auto review (workspace-write sandbox with automatic review)',
  'agent-full-access': 'Full access (danger-full-access sandbox)',
};

function actionInstructions(profile) {
  const rules = [];
  for (const [mode, label] of Object.entries(permissionModes)) {
    const instructions = [];
    if (profile.patch && profile[mode + '.patchOnlyEdits']) {
      instructions.push('Use apply_patch to edit text files. Make one apply_patch call per file.');
    }
    if (profile.commands && profile[mode + '.approveShell']) {
      instructions.push('Ask the user for confirmation before running any shell command.');
    }
    if ((profile.webSearch ?? profile.plugins) && profile[mode + '.approveWebSearch']) {
      instructions.push('Show the planned search query in chat and wait for approval before each web search.');
    }
    if (instructions.length) rules.push('- ' + label + ': ' + instructions.join(' '));
  }
  return rules.length ? '# Tool-use instructions\nApply only the rules for the current permission mode. ' +
    'If that mode is absent, no extra rules apply.\n' + rules.join('\n') : '';
}

function profileInstructions(profile) {
  return [
    profile.custom,
    profile.patch && 'Invoke apply_patch directly as a dedicated tool so the IDE can display the diff. Never invoke apply_patch through a shell command. If the dedicated tool is unavailable, report that it is unavailable before attempting the edit.',
    actionInstructions(profile),
    capabilityOffer(profile),
  ]
    .filter((value) => typeof value === 'string' && value.trim());
}

function configureSessionContext(config, effective, ollama) {
  if (!contextProfile) return config;
  const profile = contextProfile;
  const features = { ...config.features };
  if (!profile.plugins) Object.assign(features, { apps: false, plugins: false });
  if (!profile.commands) Object.assign(features, { shell_tool: false, unified_exec: false });
  if (!profile.commands || !profile.patch) {
    Object.assign(features, { code_mode: false, code_mode_only: false, code_mode_host: false });
  }
  features.apply_patch_freeform = Boolean(profile.patch);
  if (!profile.images) features.view_image = false;
  const allowedMcp = selectedMcpTools(profile);
  const configuredMcp = { ...effective.mcp_servers, ...config.mcp_servers };
  const mcpServers = Object.fromEntries(Object.entries(configuredMcp).map(([name, server]) => {
    if (!allowedMcp.has(name)) return [name, { enabled: false }];
    const tools = allowedMcp.get(name);
    if (tools === null) return [name, { ...(config.mcp_servers?.[name] ?? {}) }];
    const configured = Array.isArray(server.enabled_tools) ? server.enabled_tools : [...tools];
    return [name, { ...(config.mcp_servers?.[name] ?? {}), enabled_tools: configured.filter((tool) => tools.has(tool)) }];
  }));
  const result = {
    ...config,
    features,
    mcp_servers: mcpServers,
    ...(!workspaceEnabled(profile) && !profile.project ? { project_doc_max_bytes: 0 } : {}),
    ...(!(profile.webSearch ?? profile.plugins) ? { web_search: 'disabled' } : {}),
  };
  if (!ollama && tokenLimit(profile.window)) result.model_context_window = profile.window;
  if (tokenLimit(profile.compactAt)) result.model_auto_compact_token_limit = profile.compactAt;
  if (!ollama) {
    const instructions = [config.developer_instructions ?? effective.developer_instructions,
      ...profileInstructions(profile)]
      .filter((value) => typeof value === 'string' && value.trim());
    if (instructions.length) result.developer_instructions = instructions.join('\n\n');
  }
  return result;
}

function instructionSection(text) {
  const prefix = text.trimStart();
  if (prefix.startsWith('<skills_instructions>')) return 'skills';
  if (/^(?:# AGENTS\.md instructions|<agents_md[>\s]|<user_instructions[>\s])/.test(prefix)) return 'project';
  if (/^<(?:environment_context|permissions instructions)[>\s]/.test(prefix)) return 'environment';
  if (/^<(?:multi_agent(?:_role|_mode|_usage_hint)?|collaboration_mode)[>\s]/.test(prefix)) return 'collaboration';
  if (/^<(?:plugins_instructions|apps_instructions)[>\s]/.test(prefix)) return 'plugins';
  if (prefix.startsWith('<context ref=') || /\n<context ref=/.test(text)) return 'attachments';
  if (/^<(?:conversation_summary|summary)[>\s]/.test(prefix)) return 'summaries';
  return null;
}

function isMcpToolAllowed(name, servers) {
  for (const [server, tools] of servers) {
    const prefix = 'mcp__' + server + '__';
    if (name.startsWith(prefix) && (tools === null || tools.has(name.slice(prefix.length)))) return true;
  }
  return false;
}

const workspaceToolGroups = new Map([
  ['exec_command', 'commands'], ['write_stdin', 'commands'], ['shell', 'commands'], ['shell_command', 'commands'],
  ['apply_patch', 'patch'], ['view_image', 'images']
]);

function workspaceEnabled(profile) {
  return profile.commands || profile.patch || profile.images;
}

const baseInstructionGroups = {
  style: new Set(['personality', 'writing style', 'intermediate commentary', 'final answer', 'writing for others']),
  skills: new Set(['using skills', 'when to use a skill', 'how to use skills']),
  plugins: new Set(['plugins and apps', 'decision boundary']),
};

function filterBaseInstructions(instructions, profile) {
  if (typeof instructions !== 'string') return instructions;
  return instructions.split(/(?=^#{1,4} )/m).filter((part) => {
    const heading = /^#{1,4} (.+)/.exec(part)?.[1]?.trim().toLowerCase();
    return !heading || Object.entries(baseInstructionGroups).every(([key, headings]) =>
      profile[key] || !headings.has(heading));
  }).join('').trim();
}

function selectContextTools(tools, profile, ollama) {
  const servers = selectedMcpTools(profile);
  return tools.flatMap((tool) => {
    if (tool?.type === 'namespace' && Array.isArray(tool.tools)) {
      const name = tool.name ?? tool.namespace ?? '';
      const members = name.startsWith('mcp__')
        ? tool.tools.filter((member) => isMcpToolAllowed(name.replace(/__$/, '') + '__' + (member?.name ?? ''), servers))
        : selectContextTools(tool.tools, profile, ollama);
      return members.length ? [{ ...tool, tools: members }] : [];
    }
    const name = tool?.name ?? tool?.function?.name ?? '';
    if (name.startsWith('mcp__')) return isMcpToolAllowed(name, servers) ? [tool] : [];
    if (workspaceToolGroups.has(name)) return profile[workspaceToolGroups.get(name)] ? [tool] : [];
    const type = tool?.type === 'function' ? name : tool?.type ?? name;
    if (/^web_search(?:_preview)?$/.test(type)) return (profile.webSearch ?? profile.plugins) ? [tool] : [];
    if (ollama || /^(?:image_generation|computer_use(?:_preview)?)$/.test(type)) return profile.plugins ? [tool] : [];
    return [tool];
  });
}

function applyOllamaContext(request, profile) {
  if (!profile) return;
  const auxiliary = promptPurpose(request) !== null;
  if (Array.isArray(request.tools)) {
    const tools = request.tools;
    request.tools = auxiliary ? [] : selectContextTools(tools, profile, true);
    if (tools.length !== request.tools.length || tools.some((tool, index) => request.tools[index] !== tool)) {
      if (request.tool_choice !== 'none') delete request.tool_choice;
      if (!request.tools.length) delete request.parallel_tool_calls;
    }
  }
  if (!profile.base || auxiliary) {
    delete request.instructions;
    delete request.base_instructions;
  } else {
    for (const field of ['instructions', 'base_instructions']) {
      if (typeof request[field] === 'string') request[field] = filterBaseInstructions(request[field], profile);
    }
  }
  const toolInstructions = auxiliary ? '' : actionInstructions(profile);
  if (!auxiliary) {
    const instructions = [profile.custom?.trim(), toolInstructions].filter(Boolean);
    if (instructions.length) request.instructions = [request.instructions, ...instructions].filter(Boolean).join('\n\n');
  }
  if (!Array.isArray(request.input)) return;
  const isUserContent = (text) => {
    if (typeof text !== 'string') return true;
    const section = instructionSection(text);
    return !section || section === 'attachments';
  };
  const latestUser = request.input.findLastIndex((item) => item?.role === 'user' &&
    (typeof item.content === 'string' ? isUserContent(item.content) :
      Array.isArray(item.content) && item.content.some((part) => part && isUserContent(part.text))));
  const hasTools = request.tools?.length > 0;
  const workspace = workspaceEnabled(profile);
  const needsPermissions = workspace || Boolean(toolInstructions);
  request.input = request.input.flatMap((item, index) => {
    if (!item || typeof item !== 'object') return [];
    const role = item.role;
    if (!role) {
      const isToolItem = /(?:_call(?:_output)?|tool_result)$/.test(item.type ?? '');
      const currentToolItem = index > latestUser && hasTools;
      if (profile.history && profile.summaries && (item.type === 'compaction' || item.type === 'compaction_summary')) return [item];
      return isToolItem && (currentToolItem || profile.history && profile.toolResults) ? [item] : [];
    }
    if (role === 'assistant') return profile.history || index > latestUser ? [item] : [];
    if (!Array.isArray(item.content) && typeof item.content !== 'string') return [];
    const parts = typeof item.content === 'string' ? [{ type: 'input_text', text: item.content }] : item.content;
    const content = parts.filter((part) => {
      if (!part || typeof part !== 'object') return false;
      if (typeof part.text !== 'string') return role === 'user' && profile.attachments &&
        (profile.history || index === latestUser);
      const section = instructionSection(part.text);
      if (section === 'attachments') return profile.attachments && (profile.history || index === latestUser);
      if (section === 'summaries') return profile.history && profile.summaries;
      if (index === latestUser) return true;
      if (auxiliary && role !== 'user') return false;
      if (section) return profile[section] || (section === 'project' && workspace) ||
        (section === 'environment' && needsPermissions);
      if (role === 'user') return profile.history;
      return profile.other;
    });
    if (!content.length) return [];
    return [{ ...item, content: typeof item.content === 'string' ? content[0].text : content }];
  });
  const offer = auxiliary ? '' : capabilityOffer(profile);
  if (offer) request.input.unshift({ type: 'message', role: 'developer', content: [{ type: 'input_text', text: offer }] });
}

function visibleHeaders(headers) {
  if (!headers) return null;
  return Object.fromEntries(Object.entries(headers).map(([name, value]) =>
    [name, /authorization|cookie|credential|secret|signature|token|key|password/i.test(name) ? '[redacted]' : value]));
}

function visibleUrl(target) {
  const url = new URL(target);
  url.username = '';
  url.password = '';
  for (const name of new Set(url.searchParams.keys())) {
    if (/auth|credential|secret|signature|token|key|password/i.test(name)) url.searchParams.set(name, '[redacted]');
  }
  return url.href;
}

function projectRecordedContext(source, applied, profile) {
  const current = profileInstructions(applied).join('\n\n');
  const next = profileInstructions(profile).join('\n\n');
  const replaceInstructions = (text) => {
    if (typeof text !== 'string' || !current) return text;
    if (text === current) return next;
    const suffix = '\n\n' + current;
    if (text.endsWith(suffix)) return [text.slice(0, -suffix.length), next].filter(Boolean).join('\n\n');
    return text;
  };
  const keepPart = (text) => {
    if (typeof text !== 'string') return true;
    const section = instructionSection(text);
    if (section === 'project') return profile.project || workspaceEnabled(profile);
    if (section === 'plugins') return profile.plugins;
    return true;
  };
  const request = { ...source };
  if (Array.isArray(request.tools)) request.tools = selectContextTools(request.tools, profile, false);
  if (typeof request.instructions === 'string') request.instructions = replaceInstructions(request.instructions);
  if (typeof request.base_instructions === 'string') {
    request.base_instructions = replaceInstructions(request.base_instructions);
  } else if (typeof request.base_instructions?.text === 'string') {
    request.base_instructions = { ...request.base_instructions, text: replaceInstructions(request.base_instructions.text) };
  }
  if (Array.isArray(request.input)) request.input = request.input.flatMap((item) => {
    if (item?.role !== 'developer' && item?.role !== 'system' && item?.role !== 'user') return [item];
    const edit = item.role === 'developer' ? replaceInstructions : (text) => text;
    if (typeof item.content === 'string') {
      if (!keepPart(item.content)) return [];
      const content = edit(item.content);
      return content ? [{ ...item, content }] : [];
    }
    if (!Array.isArray(item.content)) return [item];
    const content = item.content.filter((part) => keepPart(part?.text)).flatMap((part) => {
      if (typeof part?.text !== 'string') return [part];
      const text = edit(part.text);
      return text === part.text ? [part] : text ? [{ ...part, text }] : [];
    });
    return content.length ? [{ ...item, content }] : [];
  });
  return request;
}

function contextDiff({ body, preparedPrompt }, applied, draft, source) {
  const recorded = preparedPrompt ?? body?.request ?? body;
  const render = (profile) => {
    let request = null;
    if (source) {
      request = JSON.parse(source);
      applyOllamaContext(request, profile);
      prepareOllamaPatchRequest(request);
    } else if (recorded) {
      request = projectRecordedContext(recorded, applied, profile);
    }
    const options = Object.keys(draft).filter((key) => profile[key] === true);
    return JSON.stringify({
      enabledOptions: options,
      developerInstructions: profileInstructions(profile).flatMap((part) => part.split('\n')),
      allowedMcp: profile.mcp ?? [],
      [preparedPrompt ? 'preparedPrompt' : 'body']: request,
    }, null, 2);
  };
  return { before: render(applied), after: render(draft) };
}

function createJetBrainsSettings() {
  const enabled = (name) => process.env[name]?.trim().toLowerCase() !== 'false';
  const refreshThread = process.env.CODEX_ACP_REFRESH_INSTRUCTIONS;
  delete process.env.CODEX_ACP_REFRESH_INSTRUCTIONS;
  return {
    titles: enabled('CODEX_ACP_JETBRAINS_GENERATE_TITLES'),
    suggestions: enabled('CODEX_ACP_PROMPT_SUGGESTIONS'),
    capture: process.env.CODEX_ACP_JETBRAINS_CAPTURE_REQUESTS === 'true',
    contextProfile,
    configureSessionContext,
    refreshThread,
    instructionUpdate() {
      const current = profileInstructions(contextProfile).join('\n\n');
      return 'Codex ACP settings update. Replace previous Codex ACP custom instructions, tool-use rules ' +
        'and capability requests with the following current settings.\n\n' +
        (current || 'All optional Codex ACP instructions are disabled.');
    },
    previewSource: null,
    requests: new Map(),
    requestBytes: 0,
    traceRoot: null,
    traceRequests: new Map(),
    clearedAt: 0,
    describe() {
      return { titles: this.titles, suggestions: this.suggestions, capture: this.capture };
    },
    clearRequests() {
      this.previewSource = null;
      this.requests.clear();
      this.requestBytes = 0;
      this.traceRequests.clear();
      this.clearedAt = Date.now();
    },
  };
}

function promptPurpose(request) {
  const prompt = request.request ?? request;
  if (prompt.text?.format?.schema?.properties?.title) return 'Chat title';
  const lastUser = Array.isArray(prompt.input) ? prompt.input.findLast((item) => item?.role === 'user') : null;
  const text = Array.isArray(lastUser?.content)
    ? lastUser.content.find((part) => typeof part?.text === 'string')?.text : lastUser?.content;
  if (typeof text === 'string' && text.startsWith('This is an app-generated request for a suggested next user message.')) {
    return 'Next-message suggestion';
  }
  if (typeof text === 'string' && text.startsWith('Your task is to generate a very short title for a conversation')) {
    return 'Chat title';
  }
  return null;
}

function trimOllamaJournal(settings) {
  while (settings.requests.size > maxRecordedRequests || settings.requestBytes > maxRecordedRequestBytes) {
    const oldest = settings.requests.values().next().value;
    settings.requests.delete(oldest.id);
    if (oldest.body !== null) settings.requestBytes -= oldest.bytes;
    settings.requestBytes -= oldest.responseBytes;
    if (settings.previewSource?.id === oldest.id) settings.previewSource = null;
  }
}

function recordOllamaRequest(request, body, target, path, modelRequestedByCodex, routing) {
  const settings = process[Symbol.for(jetBrainsSettingsKey)];
  if (!settings?.capture) return null;
  const bytes = Buffer.byteLength(body);
  const entry = {
    id: randomUUID(),
    startedAt: Date.now(),
    destination: target.origin + target.pathname,
    model: request.model ?? null,
    modelRequestedByCodex,
    ...routing.modelBilling.get(request.model),
    purpose: path === '/responses/compact' ? 'Context compaction' : promptPurpose(request),
    bytes,
    body: bytes <= maxRecordedRequestBytes ? body : null,
    status: 'Started',
    receivedAt: null,
    response: null,
    responseBytes: 0,
    usage: null,
  };
  settings.requests.set(entry.id, entry);
  if (entry.body !== null) settings.requestBytes += bytes;
  trimOllamaJournal(settings);
  return entry;
}

async function* recordOllamaResponse(stream, entry, sse) {
  const settings = process[Symbol.for(jetBrainsSettingsKey)];
  const decoder = new TextDecoder();
  let pending = '';
  let ignoreLine = false;
  let chunks = [];
  let bytes = 0;
  let complete = false;
  let finalStatus = null;
  const update = (response) => {
    entry.usage = response?.usage ?? entry.usage;
    switch (response?.status) {
      case 'completed': finalStatus = 'Completed'; break;
      case 'failed': finalStatus = 'Failed'; break;
      case 'incomplete': finalStatus = 'Incomplete'; break;
      case 'cancelled': finalStatus = 'Cancelled'; break;
    }
  };
  const readEvent = () => {
    if (!pending.startsWith('data:') || !/"response\.(?:completed|failed|incomplete|cancelled)"/.test(pending)) return;
    try { update(JSON.parse(pending.slice(5)).response); } catch {}
  };
  try {
    for await (const chunk of stream) {
      const buffer = typeof chunk === 'string' ? Buffer.from(chunk) : chunk;
      if (chunks !== null) {
        bytes += buffer.length;
        const requestBytes = entry.body === null ? 0 : entry.bytes;
        if (bytes > maxRecordedResponseBytes || requestBytes + bytes > maxRecordedRequestBytes ||
            settings.requests.get(entry.id) !== entry) chunks = null;
        else chunks.push(buffer);
      }
      if (sse) {
        const lines = decoder.decode(buffer, { stream: true }).split('\n');
        for (let index = 0; index < lines.length; index++) {
          if (!ignoreLine) {
            if (pending.length + lines[index].length <= 1024 * 1024) {
              pending += lines[index];
            } else {
              pending = '';
              ignoreLine = true;
            }
          }
          if (index < lines.length - 1) {
            readEvent();
            pending = '';
            ignoreLine = false;
          }
        }
      }
      yield chunk;
    }
    if (sse) {
      pending += decoder.decode();
      readEvent();
    }
    complete = true;
  } finally {
    if (settings.requests.get(entry.id) === entry && chunks !== null) {
      entry.response = Buffer.concat(chunks, bytes).toString('utf8');
      entry.responseBytes = bytes;
      settings.requestBytes += bytes;
      if (!sse) {
        try { update(JSON.parse(entry.response)); } catch {}
      }
      trimOllamaJournal(settings);
    }
    entry.receivedAt = Date.now();
    entry.status = entry.httpStatus >= 400 ? 'Failed' : finalStatus ?? (complete ? 'Completed' : 'Cancelled');
  }
}

function captureIsComplete(reference) {
  return reference?.shard != null && (!reference.capture || reference.capture.status === 'complete') &&
    (reference.parts ?? []).every(captureIsComplete);
}

async function readTraceBody(bundle, reference, shards = new Map()) {
  if (!captureIsComplete(reference)) return null;
  let bytes = 0;
  async function assemble(ref) {
    const number = ref.shard;
    if (!Number.isSafeInteger(number) || number < 1) throw new Error('Invalid Codex trace shard.');
    const path = join(bundle, 'payloads', String(number).padStart(6, '0') + '.zst');
    let data = shards.get(path);
    if (!data) {
      data = await decompressTraceShard(await readFile(path), {
        finishFlush: zlibConstants.ZSTD_e_flush,
        maxOutputLength: maxRecordedRequestBytes * 2,
      });
      shards.set(path, data);
      if (shards.size > 2) shards.delete(shards.keys().next().value);
    }
    // Codex stores each record as an ID length, a payload length, then the ID and payload bytes.
    for (let offset = 0; offset + 10 <= data.length;) {
      const idStart = offset + 10;
      const start = idStart + data.readUInt16LE(offset);
      const end = start + Number(data.readBigUInt64LE(offset + 2));
      if (end > data.length) break;
      if (data.toString('utf8', idStart, start) === ref.raw_payload_id) {
        bytes += end - start;
        if (bytes > maxRecordedRequestBytes) throw new Error('The trace body exceeds the viewer size limit.');
        const content = data.toString('utf8', start, end);
        const parts = ref.parts ?? [];
        if (!parts.length) return content;
        const fragments = JSON.parse(content);
        if (!Array.isArray(fragments) || fragments.length !== parts.length + 1 ||
          fragments.some((fragment) => typeof fragment !== 'string')) {
          throw new Error('Invalid Codex trace payload fragments.');
        }
        let body = fragments[0];
        for (const [index, part] of parts.entries()) body += await assemble(part) + fragments[index + 1];
        return body;
      }
      offset = end;
    }
    throw new Error('Codex has not published the trace body yet.');
  }
  return await assemble(reference);
}

async function listTraceRequests(settings) {
  const clearedAt = settings.clearedAt;
  const root = settings.traceRoot;
  const folders = (await readdir(root, { withFileTypes: true }))
    .filter((entry) => entry.isDirectory() && entry.name.startsWith('trace-'));
  const bundles = await Promise.all(folders.map(async (entry) => {
    const path = join(root, entry.name);
    const details = await stat(join(path, 'trace.jsonl')).catch(() => null);
    return details && details.mtimeMs >= clearedAt ? { path, modified: details.mtimeMs } : null;
  }));
  const requests = new Map();
  for (const bundle of bundles.filter(Boolean).sort((a, b) => b.modified - a.modified).slice(0, maxRecordedRequests)) {
    const input = createReadStream(join(bundle.path, 'trace.jsonl'), { encoding: 'utf8' });
    for await (const line of createInterface({ input, crlfDelay: Infinity })) {
      let event;
      try {
        event = JSON.parse(line);
      } catch {
        continue;
      }
      const payload = event.payload;
      if (!payload || event.wall_time_unix_ms < clearedAt) continue;
      const id = payload.inference_call_id ?? payload.compaction_request_id;
      if (payload.type === 'inference_started' || payload.type === 'compaction_request_started') {
        if (typeof id !== 'string') continue;
        requests.set(id, {
          id,
          startedAt: event.wall_time_unix_ms,
          destination: payload.provider_name,
          model: payload.model,
          threadId: payload.thread_id,
          purpose: payload.type === 'compaction_request_started' ? 'Context compaction' : null,
          status: 'Started',
          bodyAvailable: captureIsComplete(payload.request_payload),
          preparedAvailable: captureIsComplete(payload.prepared_prompt_payload),
          warmupAvailable: captureIsComplete(payload.warmup_context_payload),
          bundle: bundle.path,
          request: payload.request_payload,
          prepared: payload.prepared_prompt_payload,
          warmup: payload.warmup_context_payload,
          response: null,
          receivedAt: null,
        });
      } else {
        const row = requests.get(id);
        if (!row) continue;
        if (payload.type.endsWith('_completed')) row.status = 'Completed';
        else if (payload.type.endsWith('_failed')) row.status = 'Failed';
        else if (payload.type.endsWith('_cancelled')) row.status = 'Cancelled';
        else continue;
        row.response = payload.response_payload ?? payload.partial_response_payload ?? null;
        if (row.response || row.status === 'Completed') row.receivedAt = event.wall_time_unix_ms;
      }
    }
  }
  if (clearedAt !== settings.clearedAt) return [];
  const latest = Array.from(requests.values()).sort((a, b) => b.startedAt - a.startedAt).slice(0, maxRecordedRequests);
  settings.traceRequests = new Map(latest.map((entry) => [entry.id, entry]));
  return latest;
}

async function readTraceUsage(bundle, reference, shards) {
  try {
    const response = await readTraceBody(bundle, reference, shards);
    return response ? JSON.parse(response).token_usage ?? null : null;
  } catch {
    // Some responses are still being written or exceed the trace capture budget.
    return null;
  }
}

async function listTraceRequestSummaries(settings) {
  const clearedAt = settings.clearedAt;
  const summaries = [];
  const shards = new Map();
  const previous = settings.traceRequests;
  for (const row of await listTraceRequests(settings)) {
    const { bundle, request, prepared, warmup, response, purposeRead, ...summary } = row;
    if (!row.purpose) {
      const cached = previous.get(row.id);
      if (cached?.purposeRead) {
        row.purpose = cached.purpose;
        row.purposeRead = true;
      } else if (row.bodyAvailable) {
        try {
          row.purpose = promptPurpose(JSON.parse(await readTraceBody(bundle, request, shards)));
          row.purposeRead = true;
        } catch {
          // The trace body can still be in the process of being written.
        }
      }
    }
    summaries.push({
      ...summary, purpose: row.purpose, responseAvailable: captureIsComplete(response),
      usage: await readTraceUsage(bundle, response, shards),
    });
  }
  return clearedAt === settings.clearedAt ? summaries : [];
}

async function readRecordedRequest(settings, id, view) {
  const ollama = settings.requests.get(id);
  if (ollama) return {
    body: view === 'response' ? ollama.response : ollama.body, usage: ollama.usage, purpose: ollama.purpose,
  };
  const traced = settings.traceRequests.get(id);
  if (!traced) return { body: null };
  const reference = view === 'response' ? traced.response : view === 'prepared' ? traced.prepared
    : view === 'warmup' ? traced.warmup : traced.request;
  const body = await readTraceBody(traced.bundle, reference);
  let purpose = traced.purpose;
  if (body && !purpose && view === 'wire') {
    try { purpose = promptPurpose(JSON.parse(body)); } catch {}
  }
  const usage = await readTraceUsage(traced.bundle, traced.response);
  return { body, usage, purpose };
}

async function requestExample(settings, id, draft) {
  const rows = settings.traceRoot ? await listTraceRequests(settings) : [...settings.requests.values()].reverse();
  for (const row of rows) {
    if (row.purpose || (id && row.id !== id)) continue;
    const ollama = settings.requests.get(row.id);
    const trace = settings.traceRoot ? row : null;
    const parse = (body) => body ? JSON.parse(body) : null;
    const read = async (reference) => {
      try {
        return parse(await readTraceBody(trace.bundle, reference));
      } catch {
        return null;
      }
    };
    const [body, preparedPrompt] = trace
      ? await Promise.all([read(trace.request), read(trace.prepared)])
      : [parse(ollama?.body), null];
    if (!body && !preparedPrompt) continue;
    if ((body && promptPurpose(body)) || (preparedPrompt && promptPurpose(preparedPrompt))) continue;
    const network = ollama?.network;
    const example = {
      transport: network ? 'http' : (body?.request ?? body)?.type === 'response.create' ? 'websocket' : null,
      method: network?.method ?? null,
      url: network?.url ?? null,
      headers: network?.headers ?? null,
      body,
      ...(preparedPrompt && { preparedPrompt }),
    };
    if (!draft) {
      const warmupContext = trace ? await read(trace.warmup) : null;
      if (warmupContext) example.warmupContext = warmupContext;
      return { id: row.id, json: JSON.stringify(example, null, 2) };
    }
    const source = settings.previewSource?.id === row.id ? settings.previewSource.body : null;
    return { id: row.id, ...contextDiff(example, settings.contextProfile ?? {}, draft, source) };
  }
  return {};
}

function replaceOnce(source, original, replacement) {
  const pattern = typeof original === 'string' ? new RegExp(RegExp.escape(original), 'g') : original;
  const matches = source.matchAll(pattern);
  const match = matches.next().value;
  if (!match || !matches.next().done) {
    const anchor = typeof original === 'string' ? original.trim().split('\n', 1)[0] : original.source;
    throw new Error(`Installed codex-acp is incompatible with the Codex ACP launcher near ${anchor}`);
  }
  const updated = typeof replacement === 'function' ? replacement(match) : replacement;
  return source.slice(0, match.index) + updated + source.slice(match.index + match[0].length);
}

export function createPendingPromptQueue(equal) {
  const pending = new WeakMap();

  function enqueue(agent, { sessionId, prompt }) {
    let sessions = pending.get(agent);
    if (!sessions) {
      sessions = new Map();
      pending.set(agent, sessions);
    }
    const prompts = sessions.get(sessionId) ?? [];
    // Retrying the same message keeps its place in the queue.
    if (!prompts.some((queued) => equal(queued, prompt))) {
      prompts.push(prompt);
    }
    sessions.set(sessionId, prompts);
    return prompts;
  }

  function clear(agent, sessionId) {
    pending.get(agent)?.delete(sessionId);
  }

  function prepare(agent, params, onTurnStarted) {
    if (!pending.get(agent)?.has(params.sessionId)) return;
    const prompts = enqueue(agent, params);
    if (prompts.length > 1) {
      const prompt = prompts.flatMap((message, index) => [
        { type: 'text', text: `User message ${index + 1} of ${prompts.length}:\n` },
        ...message,
      ]);
      params = { ...params, prompt };
    }
    return {
      params,
      clear: () => clear(agent, params.sessionId),
      onTurnStarted() {
        clear(agent, params.sessionId);
        onTurnStarted?.();
      },
    };
  }

  return { enqueue, prepare, clear };
}

const sessionSupport = String.raw`
import { readFile as readJetBrainsFile, stat as statJetBrainsPath } from "node:fs/promises";
import { isAbsolute as isJetBrainsPathAbsolute, join as jetBrainsPath } from "node:path";

const jetBrainsSessionControls = process.env.CODEX_ACP_JETBRAINS_PLUGIN === "1";
const jetBrainsChatFolders = process.env.CODEX_ACP_CHAT_FOLDERS;
const jetBrainsSettings = process[Symbol.for(${JSON.stringify(jetBrainsSettingsKey)})];
const jetBrainsPendingResumes = new WeakMap();
const jetBrainsUnsentPrompts = (${createPendingPromptQueue.toString()})(isDeepStrictEqual2);
const jetBrainsAccountMismatch = "This chat was created under a different Codex account or workspace. Use Fork Chat to request a branch under the current account.";
const jetBrainsOllamaRouting = process[Symbol.for(${JSON.stringify(ollamaRoutingKey)})];

async function jetBrainsOllamaModels() {
  if (jetBrainsOllamaRouting.setupError) {
    throw RequestError.internalError(void 0, jetBrainsOllamaRouting.setupError);
  }
  return jetBrainsOllamaRouting.modelOptions;
}

function jetBrainsHistoryFailure(turn) {
  const message = turn.error?.message;
  if (!message) return null;
  return {
    turnId: turn.id,
    item: { type: "jetBrainsTurnFailure", id: turn.id + ":error", message },
    startedAtMs: null,
    completedAtMs: null,
  };
}

async function* jetBrainsHistoryWithFailures(history, turns) {
  const positions = new Map();
  const failures = [];
  try {
    for await (const page of turns) {
      for (const turn of page) {
        const position = positions.size;
        positions.set(turn.id, position);
        const entry = jetBrainsHistoryFailure(turn);
        if (entry) failures.push({ position, entry });
      }
    }
  } catch (error) {
    logger.error("Could not read saved turn errors", error);
  }
  let nextFailure = 0;
  for await (const page of history) {
    if (nextFailure === failures.length) {
      yield page;
      continue;
    }
    const entries = [];
    for (const entry of page) {
      const position = positions.get(entry.turnId);
      while (failures[nextFailure]?.position < position) {
        entries.push(failures[nextFailure++].entry);
      }
      entries.push(entry);
    }
    yield entries;
  }
  if (nextFailure < failures.length) {
    yield failures.slice(nextFailure).map(({ entry }) => entry);
  }
}

async function jetBrainsWorkingFolder(threadId, original, current = original) {
  if (!jetBrainsChatFolders) return current;
  let folder = current;
  if (/^[A-Za-z0-9_-]{1,128}$/.test(threadId)) {
    const saved = await readJetBrainsFile(jetBrainsPath(jetBrainsChatFolders, threadId + ".json"), "utf8").catch((error) => {
      if (error.code === "ENOENT") return null;
      throw error;
    });
    if (saved !== null) {
      const { original: previous, folder: replacement } = JSON.parse(saved);
      if (previous === original || previous === current) folder = replacement;
    }
  }
  const info = typeof folder === "string" && isJetBrainsPathAbsolute(folder)
    ? await statJetBrainsPath(folder).catch(() => null) : null;
  if (!info?.isDirectory()) {
    throw RequestError.invalidRequest(void 0, "The chat's working folder is unavailable. Open it from Codex History to choose another folder.");
  }
  return folder;
}

function jetBrainsInitialOptions(params, newSession = false) {
  if (!jetBrainsSessionControls) return params;
  const existing = params.configOptions ?? [];
  const options = [...existing];
  const savedModel = process.env.CODEX_ACP_PREFERRED_MODEL;
  if (newSession && savedModel && !options.some(({ configId }) => configId === MODEL_CONFIG_ID || configId === REASONING_EFFORT_CONFIG_ID)) {
    if (savedModel.includes("[")) {
      const { model, effort } = ModelId.fromString(savedModel);
      options.push({ configId: MODEL_CONFIG_ID, value: model }, { configId: REASONING_EFFORT_CONFIG_ID, value: effort });
    } else {
      options.push({ configId: MODEL_CONFIG_ID, value: savedModel });
    }
  }
  const savedMode = process.env.CODEX_ACP_PREFERRED_MODE;
  if (savedMode && !options.some(({ configId }) => configId === MODE_CONFIG_ID)) {
    options.push({ configId: MODE_CONFIG_ID, value: savedMode });
  }
  return options.length === existing.length ? params : { ...params, configOptions: options };
}

function jetBrainsResumeRejection(error) {
  if (error?.data?.reason === "thread_active_writer") {
    return "Message queued. Close this session in the other Codex client, then retry or send your next message here.";
  }
  if (error?.data?.reason === "thread_account_mismatch" ||
      (typeof error?.message === "string" && error.message.includes("created with a different ChatGPT account or workspace"))) {
    return jetBrainsAccountMismatch;
  }
}

function deferJetBrainsResume(agent, params, notice) {
  let pending = jetBrainsPendingResumes.get(agent);
  if (!pending) {
    pending = new Map();
    jetBrainsPendingResumes.set(agent, pending);
  }
  pending.set(params.sessionId, { params, notice });
}

async function attachJetBrainsSession(agent, sessionId, signal) {
  const pending = jetBrainsPendingResumes.get(agent)?.get(sessionId);
  if (!pending) return;
  signal?.throwIfAborted();
  pending.attach ??= (async () => {
    const response = await agent.resumeSession(pending.params, true);
    await agent.captureSessionSetupPublication(sessionId)();
    if (response.configOptions?.length) {
      await new ACPSessionConnection(agent.connection, sessionId).update({
        sessionUpdate: "config_option_update",
        configOptions: response.configOptions
      });
    }
  })().finally(() => { pending.attach = undefined; });
  await pending.attach;
  signal?.throwIfAborted();
}

function jetBrainsTokenCount(value) {
  const count = (key) => Number.isFinite(value?.[key]) ? value[key] : null;
  const total = count("totalTokens");
  const input = count("inputTokens");
  const cached = count("cachedInputTokens");
  const write = count("cacheWriteInputTokens") ?? 0;
  const output = count("outputTokens");
  if (total === null || input === null || cached === null || output === null) return "нет данных";
  return total.toLocaleString("en-US") + " total (" + input.toLocaleString("en-US") + " input, " + cached.toLocaleString("en-US") + " cached" +
    (write > 0 ? ", " + write.toLocaleString("en-US") + " cache write" : "") + ", " + output.toLocaleString("en-US") + " output)";
}

async function jetBrainsOllamaStatus(agent, params, model) {
  const routing = jetBrainsOllamaRouting;
  const live = agent.sessions.get(params.sessionId);
  if (!live && params.sessionId) {
    throw RequestError.internalError(void 0, "Open this chat with Ollama to see its status.");
  }
  const current = model || live?.currentModelId || routing.selectedModel || routing.defaultModel;
  if (!current) throw RequestError.internalError(void 0, "Select an Ollama model to see its status.");
  const providerLines = [
    "**Provider:** Ollama",
    "**Server:** data not available",
  ];
  const modelLines = ["**Model:** " + current];
  let details = null;
  let modelContext = null;
  let input = null;
  try {
    const [version, modelInfo] = await Promise.all([
      routing.ollamaRead("/api/version", "GET"),
      routing.modelDetails(current),
    ]);
    if (typeof version.version !== "string" || !version.version) throw new Error("No Ollama server version");
    providerLines.push("**Server version:** " + version.version, "**Server address:** " + routing.apiRoot);
    if (!Array.isArray(modelInfo?.capabilities)) throw new Error("Model capabilities are unavailable");
    details = modelInfo;
    modelContext = routing.contextLength(details);
    input = ["text", ...(details.capabilities.includes("vision") ? ["image"] : [])].join(", ");
    modelLines.push("**Input:** " + input);
  } catch (error) {
    providerLines.push("**Server status:** недоступен — " + (error?.message || "unknown error"));
  }
  const sessionWindow = Number.isFinite(live?.modelContextWindow) && live.modelContextWindow > 0 ? live.modelContextWindow : null;
  const used = Number.isFinite(live?.lastTokenUsage?.totalTokens) ? live.lastTokenUsage.totalTokens : null;
  const localLines = [
    "**Directory:** " + (live?.cwd || params.cwd || ""),
    "**Session:** " + (live?.sessionId || params.sessionId || "новый чат"),
  ];
  const usageLines = [
    "**Context used in this chat:** " + (used === null || sessionWindow === null ? "нет данных" : used.toLocaleString("en-US") + " из " + sessionWindow.toLocaleString("en-US") + " токенов (" + Math.round(100 * used / sessionWindow) + "%)"),
  ];
  usageLines.push("**Configured compaction threshold:** " + (jetBrainsSettings.contextProfile?.compactAt?.toLocaleString("en-US") ?? "Automatic (Codex)"));
  if (modelContext !== null && modelContext !== sessionWindow) {
    usageLines.push("**Model context length:** " + modelContext.toLocaleString("en-US") + " токенов (заявлено Ollama для модели)");
  }
  if (sessionWindow !== null && modelContext !== null && sessionWindow !== modelContext) {
    usageLines.push("**Note:** Codex использует лимит " + sessionWindow.toLocaleString("en-US") + " для подсчёта заполнения этого чата. Он отличается от заявленного контекста модели.");
  }
  usageLines.push("**Token usage:** " + jetBrainsTokenCount(live?.totalTokenUsage), "**Account limits:** нет данных");
  const account = agent.availableCommands.formatAccountInfo(live?.account);
  if (account && account !== "not logged in") localLines.push("**Codex account (not used by Ollama):** " + account);
  return {
    provider: "ollama",
    model: current,
    input: input ? input.split(", ") : null,
    message: [...providerLines, ...modelLines, "", ...localLines, "", ...usageLines].join("  \n"),
    account: account || "not logged in",
    workspace: null,
    signedIn: live?.account != null,
    hasSessionDetails: Boolean(live),
  };
}
`;

const fileReferencesSupport = String.raw`
import { statSync as statReferenceFile } from "node:fs";
import {
  isAbsolute as isReferencePathAbsolute,
  relative as relativeReferencePath,
  resolve as resolveReferencePath,
  sep as referencePathSeparator
} from "node:path";
import { fileURLToPath as referenceFileURLToPath, pathToFileURL as referencePathToFileURL } from "node:url";

const jetBrainsMarkdownLink = /(?<![!\\])\[(?:\\.|[^\]\\\r\n])+\]\((?:<((?:\\.|[^>\\\r\n])+)>|((?:\\.|[^\s()\\])+))\)/;
const jetBrainsMarkdownLinkAt = new RegExp(jetBrainsMarkdownLink.source, "y");

function readJetBrainsMarkdownLink(text, index) {
  jetBrainsMarkdownLinkAt.lastIndex = index;
  const match = jetBrainsMarkdownLinkAt.exec(text);
  if (match) return match;

  // A local link can straddle deltas. Only hold back the current line.
  const remaining = text.slice(index, index + MAX_CITATION_LENGTH);
  if (remaining.length < text.length - index || /[\r\n]/.test(remaining)) return null;
  const bracket = remaining.indexOf("]");
  if (bracket < 0 || bracket === remaining.length - 1) return "partial";
  return remaining[bracket + 1] === "(" && !remaining.includes(")", bracket + 2) ? "partial" : null;
}

function jetBrainsFileLocation(destination, cwd) {
  const target = destination.replace(/\\([\\()<>])/g, "$1");
  const suffix = /(?::(\d+)(?::\d+)?|#L(\d+)(?:-L\d+)?)$/.exec(target);
  const line = Number(suffix?.[1] ?? suffix?.[2]);
  const file = suffix ? target.slice(0, suffix.index) : target;
  if (!file || /^(?:#|\/\/|\\\\)/.test(file)) return null;

  try {
    let absolutePath;
    if (file.startsWith("file:")) {
      const uri = new URL(file);
      if (uri.hostname && uri.hostname !== "localhost") return null;
      absolutePath = referenceFileURLToPath(uri);
    } else {
      if (!isReferencePathAbsolute(file) && /^[A-Za-z][\w+.-]*:/.test(file)) return null;
      absolutePath = resolveReferencePath(cwd, decodeURIComponent(file));
    }
    if (!statReferenceFile(absolutePath, { throwIfNoEntry: false })?.isFile()) return null;
    const location = { path: absolutePath };
    if (Number.isInteger(line) && line > 0 && line <= 4294967295) location.line = line;
    return location;
  } catch {
    // Unavailable files and malformed destinations do not interrupt the chat.
    return null;
  }
}

function jetBrainsPathLabel(location, projectRoot) {
  const relative = relativeReferencePath(projectRoot, location.path);
  const inProject = relative && relative !== ".." &&
    !relative.startsWith(".." + referencePathSeparator) && !isReferencePathAbsolute(relative);
  const path = inProject ? relative.split(referencePathSeparator).join("/") : location.path;
  if (jetBrainsSessionControls) {
    const url = referencePathToFileURL(location.path);
    if (location.line !== undefined) url.hash = "L" + location.line;
    const name = path.replace(/([\\\[\]*_\x60~<>])/g, "\\$1");
    const link = "[" + name + "](<" + url.href + ">)";
    return location.line === undefined ? link : link + ":" + location.line;
  }
  const label = location.line === undefined ? path : path + ":" + location.line;
  const ticks = label.match(/\x60+/g) ?? [];
  if (ticks.length === 0) return "\x60" + label + "\x60";
  const fence = "\x60".repeat(1 + Math.max(...ticks.map((run) => run.length)));
  return fence + " " + label + " " + fence;
}

function createJetBrainsAnswerStream(projectRoot) {
  // ACP 2.14 processes heartbeat blocks and file citations in the same stream.
  const stream = typeof AgentMessageTextStream === "function" ? new AgentMessageTextStream() : new FileCitationStream();
  const citations = stream instanceof FileCitationStream ? stream : stream.streams.find((step) => step instanceof FileCitationStream);
  citations.jetBrainsProjectRoot = projectRoot;
  return stream;
}

function renderJetBrainsAnswer(text, cwd, projectRoot) {
  const stream = createJetBrainsAnswerStream(projectRoot);
  return stream.push(text, cwd) + stream.flush(cwd);
}

`;

function patchBridge(source) {
  const usesJetBrainsPlugin = process.env.CODEX_ACP_JETBRAINS_PLUGIN === '1';
  if (usesJetBrainsPlugin && process.env.CODEX_ACP_JETBRAINS_OLLAMA === '1') {
    const catalogPath = process[Symbol.for(ollamaRoutingKey)]?.catalogPath;
    if (catalogPath) {
      const startup = '  const startup = appServerStartup(startupState);';
      source = replaceOnce(source, startup,
        `  startupState.appServerStartupArgs.push(...configOverride("model_catalog_json", ${JSON.stringify(catalogPath)}));\n${startup}`);
    }
    source = replaceOnce(source, /^  async fetchCodexModels\(\) \{\n[\s\S]*?^  \}$/gm, `  async fetchCodexModels() {
    return jetBrainsOllamaModels();
  }`);
    source = source.replaceAll(
      'RequestError.invalidRequest("The current model does not support image input")',
      'RequestError.invalidRequest(void 0, "The current model does not support image input")');
    source = replaceOnce(source, `  createModelId(availableModels, modelId, reasoningEffort) {
    const selectedModel = availableModels.find((m) => m.id === modelId);`, `  createModelId(availableModels, modelId, reasoningEffort) {
    const selectedModel = availableModels.find((m) => m.id === modelId);
    if (!selectedModel) modelId = null;
    reasoningEffort = "none";`);
    source = replaceOnce(source, `    const codexModels = await this.fetchAvailableModels();
    if (codexModels.length === 0 && !this.isNarrowedByGateway()) {`,
      '    if (codexModels.length === 0 && !this.isNarrowedByGateway()) {');
    source = replaceOnce(source, /^    const response = await this\.codexClient\.threadStart\(\{\n      config: ([^\n]+),$/gm,
      ([, config]) => `    const codexModels = await this.fetchAvailableModels();
    const response = await this.codexClient.threadStart({
      model: codexModels.find((model) => model.isDefault)?.id,
      config: { ...${config}, model_reasoning_effort: "none" },`);
    source = replaceOnce(source,
      /^    const model = (running|restoredModel)\?\.model \?\? configured\("model"\) \?\? catalog\.find[^\n]+;\n    const effort = [^\n]+;$/gm,
      ([, restored]) => `    const model = ${restored === 'running' ? 'thread' : restored}?.model ?? catalog.find((entry) => entry.isDefault)?.id ?? null;
    const effort = "none";`);
  }
  if (usesJetBrainsPlugin) {
    // ACP 2.13 reads the workspace after constructing the config. Newer versions read it first.
    // ACP 2.17 also builds workspace metadata before the MCP server check.
    const workspaceSessionConfig = /^    const (configWithWorkspaceRoots|config2) = ([^;]+);\n(    const \{ effectiveConfig,[^\n]*\n)?(?=    (?:if \(mcpServers\.length === 0\) \{|const metadata = \{\n      \.\.\.permissionProfileMetadata,))/gm;
    source = replaceOnce(source, workspaceSessionConfig, ([, configName, initializer, workspaceRead = '']) =>
      `    const originalWorkspaceConfig = ${initializer};\n${workspaceRead}` +
      `    const ${configName} = jetBrainsSettings.configureSessionContext(originalWorkspaceConfig, effectiveConfig?.config ?? {}, Boolean(jetBrainsOllamaRouting));\n`);
    // A resumed thread can replay the previous developer message even after a config change.
    source = replaceOnce(source, '    return await this.sendRequest({ method: "thread/resume", params });',
      `    const refresh = jetBrainsSettings.refreshThread === params.threadId && jetBrainsSettings.contextProfile;
    if (refresh) {
      params = { ...params, developerInstructions: params.developerInstructions ?? params.config?.developer_instructions ?? "" };
    }
    const resumed = await this.sendRequest({ method: "thread/resume", params });
    if (refresh) {
      await this.sendRequest({
        method: "thread/inject_items",
        params: {
          threadId: params.threadId,
          items: [{ type: "message", role: "developer",
            content: [{ type: "input_text", text: jetBrainsSettings.instructionUpdate() }] }]
        }
      });
      jetBrainsSettings.refreshThread = undefined;
    }
    return resumed;`);
    source = replaceOnce(source, 'function promptSuggestionsEnabled(env = process.env) {',
      'function promptSuggestionsEnabled(env = process.env) {\n  if (jetBrainsSettings) return jetBrainsSettings.suggestions;');
    const titleFeatures = JSON.stringify({
      shell_tool: false, unified_exec: false, apply_patch_freeform: false,
      code_mode: false, code_mode_only: false, code_mode_host: false,
      incremental_exec_tools: false, incremental_tools: false,
      incremental_tools_legacy: false, incremental_tools_legacy_gcp: false,
      apps: false, plugins: false, remote_plugin: false,
      skip_host_skill_discovery: true, omit_skill_descriptions: true,
      hooks: false,
    });
    const legacyTitleThread = `    const { thread: epThread } = await this.client.threadStart({
      cwd: this.cwd,
      ephemeral: true
    });`;
    if (source.includes(legacyTitleThread)) {
      source = replaceOnce(source, legacyTitleThread, `    const { thread: epThread } = await this.client.threadStart({
      cwd: this.cwd,
      ephemeral: true,
      baseInstructions: "",
      developerInstructions: "",
      config: {
        features: ${titleFeatures},
        mcp_servers: {},
        web_search: "disabled",
        project_doc_max_bytes: 0
      }
    });`);
    } else {
      const titleThreadConfig = '      // A writable thread can enable project settings that config/read did not see.\n';
      if (source.includes(titleThreadConfig)) {
        source = replaceOnce(source, titleThreadConfig,
          '      baseInstructions: "",\n      developerInstructions: "",\n' + titleThreadConfig);
        source = replaceOnce(source, /features: \{ \.\.\.recordOrNull\(base\?\.\["features"\]\), hooks: false \},\n(\s+mcp_servers: Object\.fromEntries\(servers\.map)/g,
          ([, mcp]) => `features: { ...recordOrNull(base?.["features"]), ...${titleFeatures} },\n` +
            '        web_search: "disabled",\n        project_doc_max_bytes: 0,\n' + mcp);
      }
    }
    source = replaceOnce(source, '    if (sessionState.titleGen) {\n      sessionState.titleGen.onUserMessage(text);',
      `    if (!jetBrainsSettings.titles && text) {
      sessionState.titleGen?.markExistingTitle();
      await this.publishFallbackSessionTitle(sessionState, normalizeSessionTitle(text));
    } else if (sessionState.titleGen) {
      sessionState.titleGen.onUserMessage(text);`);
    const commandStart = /^function startFacts\((?:item|\{[^}\n]*\bcommandActions\b[^}\n]*\})\) \{$/gm;
    if (source.match(commandStart)?.length === 1) {
      source = replaceOnce(source, commandStart, ([signature]) => `function startFacts(item) {
  const facts = startCommandFacts(item);
  if (facts.input === void 0 && item.command) {
    facts.input = { command: item.command, cwd: item.cwd };
  }
  return facts;
}
${signature.replace('startFacts', 'startCommandFacts')}`);
    }
    source = replaceOnce(source, `function legacyHistoryEntries(turns) {
  return oneItemPage(turns.flatMap((turn) => turn.items.map((item) => ({
    item,
    turnId: turn.id,
    startedAtMs: null,
    completedAtMs: null
  }))));
}`, `function legacyHistoryEntries(turns) {
  return oneItemPage(turns.flatMap((turn) => {
    const entries = turn.items.map((item) => ({ item, turnId: turn.id, startedAtMs: null, completedAtMs: null }));
    const failure = jetBrainsHistoryFailure(turn);
    if (failure) entries.push(failure);
    return entries;
  }));
}`);
    const streamHistory = '  async streamThreadHistory(sessionId, thread, history, sessionState = this.getSessionState(sessionId), isOpen) {';
    source = replaceOnce(source, streamHistory, streamHistory + `
    if (this.protocolVersion === 1 && thread.historyMode === "paginated") {
      const turns = this.codexAcpClient.appServerClient.threadTurnPages({
        threadId: thread.id,
        limit: HISTORY_PAGE_TURNS,
        sortDirection: "asc",
        itemsView: "notLoaded"
      });
      history = jetBrainsHistoryWithFailures(history, turns);
    }`);
    const replayItem = '  async replayHistoryItem(item, sessionState, session, replayedEntities, cursors) {';
    source = replaceOnce(source, replayItem, replayItem + `
    if (item.type === "jetBrainsTurnFailure") {
      if (this.protocolVersion === 1) {
        await session.update({
          sessionUpdate: "session_info_update",
          _meta: withAirMeta(void 0, AIR_SESSION_FAILURE_KEY, {
            id: item.id,
            severity: "error",
            title: readableServiceErrorMessage(item.message)
          })
        });
      }
      return;
    }`);
    source = replaceOnce(source,
      '      modes: state.agentMode.toSessionModeState(state.clientCapabilities.airClient, state.availableAgentModes),',
      `      _meta: { codexAcpCommands: this.availableCommands.getBuiltinCommands(state.clientCapabilities.airClient) },
      modes: state.agentMode.toSessionModeState(state.clientCapabilities.airClient, state.availableAgentModes),`);

    // The first turn has no fork point, but a rewind can remove it and leave an empty thread.
    source = replaceOnce(source, `  /** The first item of each turn after the first one. */
  turnStarts = /* @__PURE__ */ new WeakMap();
  observe(turnId, item) {
    if (turnId === this.turnId) return;
    if (this.turnId !== null) this.turnStarts.set(item, turnId);
    this.turnId = turnId;
  }`, `  firstTurnId = null;
  turnStarts = /* @__PURE__ */ new WeakMap();
  observe(turnId, item) {
    if (turnId === this.turnId) return;
    this.firstTurnId ??= turnId;
    this.turnStarts.set(item, turnId);
    this.turnId = turnId;
  }`);
    source = replaceOnce(source,
      '    return turnId === void 0 ? null : turnStartCursor(turnId, item, updates);',
      `    if (turnId === void 0) return null;
    const cursor = turnStartCursor(turnId, item, updates);
    return cursor !== null && turnId === this.firstTurnId ? { ...cursor, capabilities: {} } : cursor;`);
    source = replaceOnce(source, '      rewindable: false,',
      '      rewindable: !read.thread.ephemeral && read.thread.historyMode === "paginated",');
    const usesPeerRewind = source.includes('    if (!this.peer.supportsRewind) {');
    const rewindCapability = /^  (supports(?:Air)?SessionRewind)\(\) \{$/m.exec(source);
    if (!usesPeerRewind && !rewindCapability) {
      throw new Error('Installed codex-acp has no compatible session rewind capability');
    }
    const supportsRewind = usesPeerRewind ? 'this.peer.supportsRewind' : `this.${rewindCapability[1]}()`;
    // Reasoning and tool generation can start well before the first visible ACP chunk.
    source = replaceOnce(source,
      /^      (?:this\.sessionState\.promptTokenUsage|this\.threadTokenUsage\(notification\.params\.threadId\))\?\.observeModelOutput\(\);$/gm,
      ([observedOutput]) => observedOutput + `
      if (this.session.protocolVersion === 1 && notification.params.threadId === this.sessionState.sessionId &&
          this.jetBrainsOutputTurn !== notification.params.turnId) {
        this.jetBrainsOutputTurn = notification.params.turnId;
        await this.session.update({
          sessionUpdate: "session_info_update", _meta: { codexAcpModelOutput: true }
        });
      }`);
    source = replaceOnce(source,
      /^    if \(cursor !== null && (clientSupportsCursors\(this\.clientCapabilities\)|this\.canPublishCursors\(sessionState\))\) \{$/gm,
      ([, canPublish]) => `    if (cursor !== null && (cursor.capabilities.fork || sessionState.rewindable && ${supportsRewind})
        && ${canPublish}) {`);
    source = replaceOnce(source,
      '  cursorForClient(cursor, sessionState) {',
      `  cursorForClient(cursor, sessionState) {
    const update = this.upstreamCursorForClient(cursor, sessionState);
    if (!update.capabilities?.rewind) return update;
    return { ...update, _meta: { ...update._meta, codexAcpRewind: {} } };
  }
  upstreamCursorForClient(cursor, sessionState) {`);
    // The local composer owns its prompt row. Return the actual turn's cursor with its prompt response.
    const promptCall = 'this.promptAfterReservation(params, signal, onTurnStarted, insertion)';
    const promptResult = `      const promptRewind = {};
      const response = await this.promptAfterReservation(params, signal, onTurnStarted, insertion, promptRewind);
      if (promptRewind.cursorId !== void 0) {
        response._meta = { ...response._meta, codexAcpRewindCursorId: promptRewind.cursorId };
      }`;
    if (source.includes('      return await ' + promptCall + ';')) {
      source = replaceOnce(source, '      return await ' + promptCall + ';', promptResult + '\n      return response;');
    } else {
      source = replaceOnce(source, '      const response = await ' + promptCall + ';', promptResult);
    }
    source = replaceOnce(source,
      /^            const cursor = sessionState\.hasTurn && !adopted( && this\.canPublishCursors\(sessionState\))?;$/gm,
      ([, publishGuard = '']) => `            const firstTurn = !sessionState.hasTurn;
            const canPublishCursor = !adopted${publishGuard};
            const canRewind = canPublishCursor && sessionState.rewindable && ${supportsRewind};
            const cursor = canPublishCursor && (!firstTurn || canRewind);
            if (canRewind && promptRewind) promptRewind.cursorId = cursorIdForTurn(turnId);`);
    source = replaceOnce(source,
      /^            if \(cursor && (liveCursorAnchor !== null|liveCursorBefore) && this\.protocolVersion === 1\) \{\n              const cursorUpdate = forkCursorUpdate\(turnId, (liveCursorAnchor|afterEntity\(liveCursorBefore\))\);$/gm,
      ([, hasAnchor, anchor]) => `            if (cursor && (${hasAnchor} || canRewind) && this.protocolVersion === 1) {
              const cursorAnchor = !firstTurn && ${hasAnchor} ? ${anchor} : null;
              const cursorUpdate = forkCursorUpdate(turnId, cursorAnchor);
              if (canRewind && !pending && !jetBrainsOllamaRouting) {
                cursorUpdate._meta = { ...cursorUpdate._meta, codexAcpCanRetry: true };
              }
              if (cursorAnchor === null) cursorUpdate.capabilities = {};`);
    source = replaceOnce(source,
      'async function resolveCursorTurn(cursorId, threadId, codexClient, historyUpdates) {',
      'async function resolveCursorTurn(cursorId, threadId, codexClient, historyUpdates, allowFirstTurn) {');
    source = replaceOnce(source, '      if (previous === null) {\n        throw RequestError.invalidParams({ cursorId },',
      '      if (previous === null && !allowFirstTurn) {\n        throw RequestError.invalidParams({ cursorId },');
    source = replaceOnce(source, 'turn.status === "inProgress" || previous.status === "inProgress"',
      'turn.status === "inProgress" || previous?.status === "inProgress"');
    source = replaceOnce(source, 'return { turnId, previousTurnId: previous.id };', 'return { turnId, previousTurnId: previous?.id };');
    if (!usesPeerRewind) {
      source = replaceOnce(source, '  resolveSessionCursorTurn(sessionId, cursorId) {',
        '  resolveSessionCursorTurn(sessionId, cursorId, allowFirstTurn = false) {');
      const cursorUpdates = 'this.codexAcpClient.appServerClient, this.turnStartUpdates);';
      if (source.includes(cursorUpdates)) {
        source = replaceOnce(source, cursorUpdates, 'this.codexAcpClient.appServerClient, this.turnStartUpdates, allowFirstTurn);');
      } else {
        const replayUpdates = 'async (item) => item.type === "userMessage" ? this.replayedUserMessageUpdates(item, this.capabilities) : []';
        source = replaceOnce(source, replayUpdates + '\n    );', replayUpdates + ',\n      allowFirstTurn\n    );');
      }
    }
    const resolveRewindCursor = usesPeerRewind
      ? 'resolveCursorTurn(cursorId, sessionId, this.codexAcpClient.appServerClient, this.turnStartUpdates'
      : 'this.resolveSessionCursorTurn(sessionId, cursorId';
    const rewindCall = '    return await this.runWithProcessCheck(() => rewindSession(params, {';
    source = replaceOnce(source, rewindCall, '    let remainingTurns;\n' + rewindCall);
    source = replaceOnce(source,
      `      resolveCursorTurn: (cursorId) => ${resolveRewindCursor}),`,
      `      resolveCursorTurn: async (cursorId) => {
        const target = await ${resolveRewindCursor}, true);
        if (params.jetBrainsRetry) {
          // Check under the rewind reservation. A late tool call or another turn must never be replayed.
          const { data: [last] } = await this.codexAcpClient.appServerClient.threadTurnsList({
            threadId: sessionId, limit: 1, sortDirection: "desc", itemsView: "full"
          });
          if (!last || last.id !== target.turnId || last.status !== "interrupted" ||
              last.items.length !== 1 || last.items[0].type !== "userMessage") {
            throw RequestError.invalidRequest(void 0, "The last turn is no longer an unanswered, interrupted message. Nothing was resent.");
          }
        }
        remainingTurns = target.previousTurnId !== void 0;
        return target;
      },`);
    source = replaceOnce(source,
      /^        (?:const \w+ = )?this\.clientDelivery\.entities\.rewind\(sessionId, cursorId\);$/gm,
      ([line]) => line + '\n        sessionState.hasTurn = remainingTurns;');

    // Before ACP 2.16 the guarded unload/resume path was only used for instruction changes.
    if (source.includes('  async resumeThreadWithInstructions(')) {
      source = replaceOnce(source, '    if (!changesSystemPrompt(request, previous)) return this.resumeThread(params);',
        '    if (!request.jetBrainsRefresh && !changesSystemPrompt(request, previous)) return this.resumeThread(params);');
    }
    source = replaceOnce(source, `  createAvailableCommands(client) {`, `  async jetBrainsRefresh({ sessionId }) {
    const state = this.sessions.get(sessionId);
    if (jetBrainsOllamaRouting || !state?.hasTurn || this.hasTurnWork(sessionId) ||
        state.subagents.hasOutstanding() || jetBrainsPendingResumes.get(this)?.has(sessionId)) return {};
    await this.ensureSessionReady(state);
    const client = this.codexAcpClient;
    return await this.runWithProcessCheck(async () => {
      const server = client.appServerClient;
      const { thread } = await server.threadRead({ threadId: sessionId });
      if (!thread.path || thread.status.type !== "idle" || await hasBackgroundTerminals(server, sessionId) ||
          this.sessions.get(sessionId) !== state || this.hasTurnWork(sessionId) || state.subagents.hasOutstanding()) return {};
      // Keep ACP's live options, cursors and handlers. session/close would terminate background work.
      const request = { sessionId, cwd: state.cwd, additionalDirectories: state.additionalDirectories,
        mcpServers: state.mcpServers, jetBrainsRefresh: true };
      if (client.restoreSession) {
        await client.restoreSession(request, undefined, { instructions: state.instructions, reload: "connection" });
      } else {
        await client.resumeSession(request, undefined, state.instructions, this.liveSessionOptions(state));
      }
      if (client.getCollaborationMode(sessionId) !== state.collaborationMode) {
        await client.setCollaborationMode(sessionId, state.collaborationMode, state.currentModelId);
      }
      return {};
    }, client);
  }
  async jetBrainsRetryRewind(params) {
    const rewind = ${usesPeerRewind ? 'this.startSessionRewind' : 'this.airRewindSession ?? this.rewindSession'};
    return await rewind.call(this, { ...params, jetBrainsRetry: true });
  }
  async jetBrainsReadSettings({ cwd }) {
    if (this.providerUpdate !== null) await this.waitForProviderUpdate();
    await this.ensureAppServer();
    const client = this.codexAcpClient.appServerClient;
    const [configuration, requirements] = await Promise.all([
      this.runWithProcessCheck(() => client.configRead({ cwd, includeLayers: true })),
      this.runWithProcessCheck(() => client.sendRequest({ method: "configRequirements/read" })).catch(() => null)
    ]);
    const features = [];
    let cursor = null;
    const seen = new Set();
    let featuresAvailable = true;
    do {
      const page = await this.runWithProcessCheck(() => client.sendRequest({
        method: "experimentalFeature/list", params: { cursor, limit: 256 }
      })).catch(() => null);
      if (!page) {
        featuresAvailable = false;
        break;
      }
      features.push(...page.data);
      cursor = page.nextCursor ?? null;
      if (cursor !== null && seen.has(cursor)) {
        featuresAvailable = false;
        break;
      }
      seen.add(cursor);
    } while (cursor !== null);
    return {
      configuration,
      features,
      featuresAvailable,
      requirements: requirements?.requirements ?? null,
      sessionOverrides: this.codexAcpClient.config ?? null,
      ...this.jetBrainsReadRuntimeSettings()
    };
  }
  jetBrainsReadRuntimeSettings() {
    const env = process.env;
    return {
      acp: jetBrainsSettings.describe(),
      contextProfile: jetBrainsSettings.contextProfile,
      ollama: Boolean(jetBrainsOllamaRouting),
      openAiTrace: jetBrainsSettings.traceRoot !== null,
      environment: Object.fromEntries([
        "CODEX_HOME", "CODEX_PATH", "CODEX_ACP_APP_SERVER_CRASH_LIMIT",
        "CODEX_ACP_APP_SERVER_CRASH_WINDOW_MS", "CODEX_ACP_PROMPT_SUGGESTIONS",
        "CODEX_ACP_JETBRAINS_GENERATE_TITLES", "CODEX_ROLLOUT_TRACE_ROOT"
      ].filter((key) => env[key] !== void 0).map((key) => [key, env[key]]))
    };
  }
  async jetBrainsWriteConfig({ keyPath, value, expectedVersion }) {
    if (this.providerUpdate !== null) await this.waitForProviderUpdate();
    await this.ensureAppServer();
    const client = this.codexAcpClient.appServerClient;
    return await this.runWithProcessCheck(() => client.configBatchWrite({
      edits: [{ keyPath, value, mergeStrategy: "replace" }],
      expectedVersion,
      reloadUserConfig: true
    }));
  }
  jetBrainsWriteRuntimeSettings({ titles, suggestions, capture }) {
    jetBrainsSettings.titles = titles;
    jetBrainsSettings.capture = capture;
    if (!capture) jetBrainsSettings.previewSource = null;
    if (jetBrainsSettings.suggestions !== suggestions) {
      jetBrainsSettings.suggestions = suggestions;
      for (const state of this.sessions.values()) {
        if (suggestions) {
          state.promptSuggestions ??= this.createPromptSuggestions(state);
        } else {
          void state.promptSuggestions?.clear();
          state.promptSuggestions = void 0;
        }
      }
    }
    return this.jetBrainsReadRuntimeSettings();
  }
  async jetBrainsListRequests() {
    return {
      ...this.jetBrainsReadRuntimeSettings(),
      requests: jetBrainsSettings.traceRoot ? await jetBrainsSettings.listTraceRequests()
        : Array.from(jetBrainsSettings.requests.values(), ({ body, response, network, ...metadata }) =>
        ({ ...metadata, bodyAvailable: body !== null, responseAvailable: response !== null })).reverse()
    };
  }
  async jetBrainsReadRequest({ id, view }) {
    return await jetBrainsSettings.readRequest(id, view);
  }
  async jetBrainsRequestExample({ id, draft }) {
    return await jetBrainsSettings.requestExample(id, draft);
  }
  jetBrainsContextBudget({ sessionId }) {
    const session = this.sessions.get(sessionId);
    if (!session) return {};
    const routing = jetBrainsOllamaRouting;
    const model = ModelId.fromString(session.currentModelId).model;
    const maximum = routing?.models.get(model)?.contextLength;
    return {
      window: session.modelContextWindow,
      maximum,
      ...(jetBrainsSettings.contextProfile?.window == null ? { automatic: session.modelContextWindow } : {}),
    };
  }
  async jetBrainsPluginStatus({ sessionId, cwd, model }) {
    if (jetBrainsOllamaRouting) return jetBrainsOllamaStatus(this, { sessionId, cwd }, model);
    if (this.providerUpdate !== null) await this.waitForProviderUpdate();
    await this.ensureAppServer();
    const { account, requiresOpenaiAuth } = await this.runWithProcessCheck(() => this.codexAcpClient.getAccount());
    let rateLimits;
    if (account || !requiresOpenaiAuth) {
      try {
        const response = await this.runWithProcessCheck(() => this.codexAcpClient.getRateLimits());
        rateLimits = createRateLimitsMap(response);
      } catch (error) {
        logger.error('Failed to load Codex status limits', error);
      }
    }
    let session = this.sessions.get(sessionId);
    if (!session && sessionId && cwd) {
      try {
        const metadata = await this.runWithProcessCheck(() => this.codexAcpClient.readSessionOptions({ sessionId, cwd }));
        session = { ...this.createSessionOptionState(metadata), sessionId, cwd };
      } catch (error) {
        logger.error('Failed to load saved session settings for Codex status', error);
      }
    }
    const status = session
      ? this.availableCommands.buildStatusMessage({ ...session, account, rateLimits })
      : this.availableCommands.formatRateLimitLines(rateLimits).join('  \\n');
    const threshold = jetBrainsSettings.contextProfile?.compactAt?.toLocaleString("en-US") ?? "Automatic (Codex)";
    const message = status + '  \\n**Configured compaction threshold:** ' + threshold;
    return {
      message,
      account: this.availableCommands.formatAccountInfo(account),
      workspace: account?.type === 'chatgpt' ? account.workspaceName : null,
      signedIn: account !== null,
      hasSessionDetails: session !== void 0
    };
  }
  async jetBrainsCliSessionSaved(sessionId) {
    if (this.providerUpdate !== null) await this.waitForProviderUpdate();
    await this.ensureAppServer();
    try {
      const thread = await this.runWithProcessCheck(() => this.codexAcpClient.readSessionHistoryMetadata(sessionId));
      if (!thread.path) return { saved: false };
      const file = await statJetBrainsPath(thread.path).catch((error) => {
        if (error.code === 'ENOENT') return null;
        throw error;
      });
      return { saved: file?.isFile() === true };
    } catch (error) {
      if (error?.code === RESOURCE_NOT_FOUND_CODE || isUnknownThreadError(error) ||
          isThreadNotFoundError(error) || isMissingRolloutError(error)) return { saved: false };
      throw error;
    }
  }
  createAvailableCommands(client) {`);
    const route = '.onRequest(methods.agent.logout, (ctx) => getAgent().logout(ctx.params))';
    source = replaceOnce(source, route, route +
      '.onRequest("_codex_acp/refresh", external_exports.object({ sessionId: external_exports.string() }), (ctx) => getAgent().jetBrainsRefresh(ctx.params))' +
      '.onRequest("_codex_acp/retry_rewind", external_exports.object({ sessionId: external_exports.string(), cursorId: external_exports.string() }), (ctx) => getAgent().jetBrainsRetryRewind(ctx.params))' +
      '.onRequest("_codex_acp/status", external_exports.object({ sessionId: external_exports.string().optional(), cwd: external_exports.string().optional(), provider: external_exports.string().optional(), model: external_exports.string().optional() }), (ctx) => getAgent().jetBrainsPluginStatus(ctx.params))' +
      '.onRequest("_codex_acp/cli_session_saved", external_exports.object({ sessionId: external_exports.string() }), (ctx) => getAgent().jetBrainsCliSessionSaved(ctx.params.sessionId))' +
      '.onRequest("_codex_acp/settings_read", external_exports.object({ cwd: external_exports.string() }), (ctx) => getAgent().jetBrainsReadSettings(ctx.params))' +
      '.onRequest("_codex_acp/settings_runtime", external_exports.object({}), () => getAgent().jetBrainsReadRuntimeSettings())' +
      '.onRequest("_codex_acp/context_budget", external_exports.object({ sessionId: external_exports.string() }), (ctx) => getAgent().jetBrainsContextBudget(ctx.params))' +
      '.onRequest("_codex_acp/config_write", external_exports.object({ keyPath: external_exports.string(), value: external_exports.unknown(), expectedVersion: external_exports.string().optional() }), (ctx) => getAgent().jetBrainsWriteConfig(ctx.params))' +
      '.onRequest("_codex_acp/settings_write", external_exports.object({ titles: external_exports.boolean(), suggestions: external_exports.boolean(), capture: external_exports.boolean() }), (ctx) => getAgent().jetBrainsWriteRuntimeSettings(ctx.params))' +
      '.onRequest("_codex_acp/requests_list", external_exports.object({}), () => getAgent().jetBrainsListRequests())' +
      '.onRequest("_codex_acp/request_example", external_exports.object({ id: external_exports.string().optional(), draft: external_exports.unknown().optional() }), (ctx) => getAgent().jetBrainsRequestExample(ctx.params))' +
      '.onRequest("_codex_acp/request_read", external_exports.object({ id: external_exports.string(), view: external_exports.string().optional() }), (ctx) => getAgent().jetBrainsReadRequest(ctx.params))' +
      '.onRequest("_codex_acp/requests_clear", external_exports.object({}), () => { jetBrainsSettings.clearRequests(); return {}; })');
  }
  for (const [name, state, count] of [['models', 'modelState', 3], ['modes', 'modeState', 4]]) {
    const option = `${name}: ${state},\n`;
    if (source.split(option).length !== count + 1) {
      throw new Error('Installed codex-acp is incompatible with the session controls');
    }
    source = source.replaceAll(option, `${name}: jetBrainsSessionControls && this.protocolVersion === 1 ? void 0 : ${state},\n`);
  }
  let projectCwd = '';
  if (usesJetBrainsPlugin && process.env.CODEX_ACP_PROJECT_ID) {
    const projectId = process.env.CODEX_ACP_PROJECT_ID;
    const cwd = process.env.CODEX_ACP_PROJECT_CWD;
    if (!cwd || !isAbsolute(cwd)) {
      throw new Error('A Codex project chat requires an absolute working folder');
    }
    projectCwd = `\n    params = { ...params, cwd: ${JSON.stringify(cwd)} };`;
    const threadStart = '    const response = await this.codexClient.threadStart({';
    source = replaceOnce(source, threadStart, threadStart + `\n      projectId: ${JSON.stringify(projectId)},`);
  }
  source = replaceOnce(source, `  async newSession(params) {
    if (this.providerUpdate !== null) {`, `  async newSession(params) {
    params = jetBrainsInitialOptions(params, true);${projectCwd}
    if (this.providerUpdate !== null) {`);
  if (usesJetBrainsPlugin) {
    const trackedResume = `  async resumeSession(params) {
    logger.log("Resuming session...", { sessionId: params.sessionId });
    const [sessionId, modelState, modeState] = await this.trackExistingSessionOpen(params, () => this.getOrCreateSession(params));`;
    if (source.includes(trackedResume)) {
      source = replaceOnce(source, trackedResume, `  async resumeSession(params, requireWriter = false) {
    return this.trackExistingSessionOpen(params, () => this.resumeSessionOnce(params, requireWriter));
  }
  async resumeSessionOnce(params, requireWriter) {
    logger.log("Resuming session...", { sessionId: params.sessionId });
    const [sessionId, modelState, modeState] = await this.getOrCreateSession(params);`);
    } else {
      source = replaceOnce(source,
        /^  async resumeSession\(params\) \{\n(    return this\.trackExistingSessionOpen[^\n]*this\.resumeSessionOnce\(params\)[^\n]*this\.resumeSessionOnce\(params\)[^\n]*)\n  \}\n  async resumeSessionOnce\(params\) \{$/gm,
        ([, resume]) => `  async resumeSession(params, requireWriter = false) {
${resume.replaceAll('this.resumeSessionOnce(params)', 'this.resumeSessionOnce(params, requireWriter)')}
  }
  async resumeSessionOnce(params, requireWriter) {`);
    }
    source = replaceOnce(source, `    logger.log("Resuming session...", { sessionId: params.sessionId });
    const [sessionId, modelState, modeState] = await this.getOrCreateSession(params);`, `    logger.log("Resuming session...", { sessionId: params.sessionId });
    let restored;
    let recordedCwd;
    let cwd = params.cwd;
    try {
      const thread = await this.runWithProcessCheck(() => this.codexAcpClient.readSessionHistoryMetadata(params.sessionId));
      recordedCwd = thread.cwd;
      cwd = await jetBrainsWorkingFolder(params.sessionId, recordedCwd);
      if (typeof cwd !== "string" || !isJetBrainsPathAbsolute(cwd)) {
        throw new Error("The saved Codex session does not have an absolute working directory");
      }
      restored = await this.getOrCreateSession(jetBrainsInitialOptions({ ...params, cwd }));
    } catch (error) {
      const notice = this.protocolVersion === 1 ? jetBrainsResumeRejection(error) : void 0;
      if (!notice) throw error;
      if (requireWriter === true) {
        throw RequestError.invalidRequest({ jetBrainsResumeNotice: true, retryable: notice !== jetBrainsAccountMismatch }, notice);
      }
      // Keep the connection available so a prompt or settings change can retry the writer lock.
      deferJetBrainsResume(this, params, notice === jetBrainsAccountMismatch ? notice : void 0);
      if (jetBrainsSessionControls) {
        try {
          // Read the saved session's options without acquiring its writer lock.
          const { configOptions } = await this.sessionOptions({ ...params, cwd });
          return configOptions ? { configOptions } : {};
        } catch (optionsError) {
          logger.error("Could not read Codex options while session resume was deferred", optionsError);
        }
      }
      return {};
    }
    jetBrainsPendingResumes.get(this)?.delete(params.sessionId);
    const [sessionId, modelState, modeState] = restored;
    this.getSessionState(sessionId).jetBrainsRecordedCwd = recordedCwd;`);
    source = replaceOnce(source, `  async promptAfterReservation(params, signal, onTurnStarted, insertion) {`, `  async promptAfterReservation(params, signal, onTurnStarted, insertion, promptRewind) {
    if (jetBrainsOllamaRouting && this.sessions.has(params.sessionId)) {
      jetBrainsOllamaRouting.selectedModel = ModelId.fromString(this.getSessionState(params.sessionId).currentModelId).model;
    }
    try {
      await attachJetBrainsSession(this, params.sessionId, signal);
    } catch (error) {
      if (!error?.data?.jetBrainsResumeNotice) throw error;
      signal?.throwIfAborted();
      if (error.data.retryable && insertion === void 0 && params.prompt.length) {
        jetBrainsUnsentPrompts.enqueue(this, params);
      }
      const notice = error.message.replace(/^Invalid request: /, "");
      await new ACPSessionConnection(this.connection, params.sessionId).update(createAgentTextMessageChunk(notice));
      return { stopReason: "end_turn" };
    }`);
    source = replaceOnce(source, /^  async setSessionMode\((_params|\{ sessionId, modeId \})\) \{$/gm,
      ([signature, params]) => `${signature}\n    await attachJetBrainsSession(this, ${params === '_params' ? '_params.sessionId' : 'sessionId'});`);
    source = replaceOnce(source, `  async setSessionConfigOption(params) {`, `  async setSessionConfigOption(params) {
    await attachJetBrainsSession(this, params.sessionId);`);
    source = replaceOnce(source, `  async unstable_setSessionModel(params) {`, `  async unstable_setSessionModel(params) {
    await attachJetBrainsSession(this, params.sessionId);`);
    source = replaceOnce(source, `  async closeSessionOnce(params, disconnected) {`, `  async closeSessionOnce(params, disconnected) {
    const pending = jetBrainsPendingResumes.get(this)?.get(params.sessionId);
    jetBrainsPendingResumes.get(this)?.delete(params.sessionId);
    jetBrainsUnsentPrompts.clear(this, params.sessionId);
    await pending?.attach?.catch(() => {});`);
    const captureSetup = `  captureSessionSetupPublication(sessionId) {
    const session = this.sessions.get(sessionId);
    const release = this.clientDelivery.captureSessionSetupRelease(sessionId);`;
    source = replaceOnce(source,
      new RegExp(RegExp.escape(captureSetup + '\n    return ') + '(?:async )?' + RegExp.escape('() => {\n      release();'), 'g'),
      captureSetup + `
    return async () => {
      release();
      const notice = this.sessions.has(sessionId) ? void 0 : jetBrainsPendingResumes.get(this)?.get(sessionId)?.notice;
      if (notice) {
        await new ACPSessionConnection(this.connection, sessionId).update(createAgentTextMessageChunk(notice)).catch((error) => {
          logger.error("Could not display the Codex account notice", error);
        });
      }`);
  }
  source = replaceOnce(source, `  push(delta, cwd) {
    const text = this.pending + delta;
    let output2 = "";
    let index = 0;
    while (index < text.length) {`, `  push(delta, cwd) {
    const text = this.pending + delta;
    let output2 = "";
    let index = 0;
    while (index < text.length) {
      const suffix = this.jetBrainsRenderedLineSuffix;
      if (suffix !== void 0) {
        const end = index + suffix.length;
        const following = text.slice(index, end);
        // Wait for the next chunk before deciding whether the line number is repeated.
        if (end >= text.length && suffix.startsWith(following)) break;
        this.jetBrainsRenderedLineSuffix = void 0;
        if (following === suffix && !/[0-9]/.test(text[end])) {
          index = end;
          continue;
        }
      }`);
  source = replaceOnce(source, `  flush() {
    const rest = this.pending;
    this.pending = "";
    return rest;`, `  flush() {
    const rest = this.pending === this.jetBrainsRenderedLineSuffix ? "" : this.pending;
    this.pending = "";
    this.jetBrainsRenderedLineSuffix = void 0;
    return rest;`);
  source = replaceOnce(source, `      const before = index > 0 ? text[index - 1] : this.previous;`, `      const before = index > 0 ? text[index - 1] : this.previous;
      if (this.jetBrainsProjectRoot !== void 0 && this.codeRun === 0 &&
          char === "[" && before !== "!" && before !== "\\\\") {
        const match = readJetBrainsMarkdownLink(text, index);
        if (match === "partial") break;
        if (match !== null) {
          const location = jetBrainsFileLocation(match[1] ?? match[2], cwd);
          output2 += location ? jetBrainsPathLabel(location, this.jetBrainsProjectRoot) : match[0];
          if (jetBrainsSessionControls && location?.line !== void 0) {
            this.jetBrainsRenderedLineSuffix = ":" + location.line;
          }
          index += match[0].length;
          continue;
        }
      }`);
  source = replaceOnce(source, `        output2 += markdownFileLink(citation.path, cwd);`, `        const location = this.jetBrainsProjectRoot === void 0 ? null : jetBrainsFileLocation(citation.path, cwd);
        output2 += location ? jetBrainsPathLabel(location, this.jetBrainsProjectRoot) : markdownFileLink(citation.path, cwd);`);
  if (source.includes('var AgentMessageTextStream = class {')) {
    source = replaceOnce(source, `      stream = new AgentMessageTextStream();`,
      `      stream = this.session.protocolVersion === 1 ? createJetBrainsAnswerStream(this.sessionState.cwd) : new AgentMessageTextStream();`);
    source = replaceOnce(source, `    const text = stream ? stream.flush(cwd) : renderAgentMessageText(item.text, cwd);`,
      `    const renderText = this.session.protocolVersion === 1 ? renderJetBrainsAnswer : renderAgentMessageText;
    const text = stream ? stream.flush(cwd) : renderText(item.text, cwd, this.sessionState.cwd);`);
    source = replaceOnce(source, `        const text = renderAgentMessageText(item.text, sessionState.cwd);`,
      `        const renderText = this.protocolVersion === 1 ? renderJetBrainsAnswer : renderAgentMessageText;
        const text = renderText(item.text, sessionState.cwd, sessionState.cwd);`);
  } else {
    source = replaceOnce(source, `      citations = new FileCitationStream();
      streams.agentMessageCitations.set(event.itemId, citations);`,
      `      citations = this.session.protocolVersion === 1 ? createJetBrainsAnswerStream(this.sessionState.cwd) : new FileCitationStream();
      streams.agentMessageCitations.set(event.itemId, citations);`);
    source = replaceOnce(source, `    const text = citations ? citations.flush() : renderFileCitations(item.text, this.workingDirectory(threadId));`, `    const renderText = this.session.protocolVersion === 1 ? renderJetBrainsAnswer : renderFileCitations;
    const text = citations ? citations.flush() : renderText(item.text, this.workingDirectory(threadId), this.sessionState.cwd);`);
    source = replaceOnce(source, `          content: { type: "text", text: renderFileCitations(item.text, sessionState.cwd) },`, `          content: { type: "text", text: (this.protocolVersion === 1 ? renderJetBrainsAnswer : renderFileCitations)(item.text, sessionState.cwd, sessionState.cwd) },`);
  }
  source = replaceOnce(source, `    const sessionState = this.getSessionState(params.sessionId);
    const clearing = sessionState.promptSuggestions?.clear();`, `    const sessionState = this.getSessionState(params.sessionId);
    if (jetBrainsOllamaRouting) {
      jetBrainsOllamaRouting.selectedModel = ModelId.fromString(sessionState.currentModelId).model;
    }
    if (this.protocolVersion === 1 && jetBrainsChatFolders) {
      const cwd = await jetBrainsWorkingFolder(params.sessionId, sessionState.jetBrainsRecordedCwd ?? sessionState.cwd, sessionState.cwd);
      if (cwd !== sessionState.cwd) {
        const client = this.codexAcpClient;
        await this.runWithProcessCheck(() => client.appServerClient.threadSettingsUpdate({ threadId: params.sessionId, cwd }), client);
        sessionState.cwd = cwd;
      }
    }
    const pending = this.protocolVersion === 1 && insertion === void 0
      ? jetBrainsUnsentPrompts.prepare(this, params, onTurnStarted) : void 0;
    if (pending) {
      params = pending.params;
      onTurnStarted = pending.onTurnStarted;
    }
    const clearing = sessionState.promptSuggestions?.clear();`);
  // Clear queued prompts only on the successful command path, after any cancellation check.
  const commandResponse = `        if (!commandResult.turnCompleted && activePrompt.interactionSignal.aborted) {
          return cancelledPromptResponse();
        }
        return this.promptResponse(sessionState);`;
  if (source.includes(commandResponse)) {
    source = replaceOnce(source, commandResponse,
      commandResponse.replace('        return this.promptResponse', '        pending?.clear();\n        return this.promptResponse'));
  } else {
    source = replaceOnce(source, `        return {
          stopReason: "end_turn",
          usage: this.buildPromptUsage(sessionState)`, `        pending?.clear();
        return {
          stopReason: "end_turn",
          usage: this.buildPromptUsage(sessionState)`);
  }

  source = replaceOnce(source, `  return patch.hunks.map((hunk) => {
    const { oldText, newText } = hunkTexts(hunk.lines);
    return { type: "diff", oldText, newText, path: targetPath, _meta: { kind: "update" } };
  });`, String.raw`  if (!path.isAbsolute(change.path) || !patch.hunks.length) {
    throw new Error("A full preview needs a local file and a text patch");
  }
  const metadata = { kind: "update", ...(movePath === null ? {} : { previousPath: change.path }) };
  try {
    const stat = fs.statSync(change.path);
    if (!stat.isFile() || stat.size > DIFF_PATCH_MAX_BYTES) {
      throw new Error("The file is unavailable for a full preview");
    }
    const oldText = new TextDecoder("utf-8", { fatal: true, ignoreBOM: true }).decode(fs.readFileSync(change.path));
    if (!fitsDiffLimit(oldText) || oldText.includes("\0")) {
      throw new Error("The original file cannot be shown in full");
    }
    const lines = oldText.match(/[^\n]*\n|[^\n]+$/g) ?? [];
    const updated = [];
    let cursor = 0;
    for (const hunk of patch.hunks) {
      const start = hunk.oldStart - 1;
      const end = start + hunk.oldLines;
      const fragment = hunkTexts(hunk.lines);
      if (!Number.isSafeInteger(start) || start < cursor || end > lines.length ||
          lines.slice(start, end).join("") !== fragment.oldText) {
        throw new Error("The patch does not match the current file");
      }
      updated.push(lines.slice(cursor, start).join(""), fragment.newText);
      cursor = end;
    }
    updated.push(lines.slice(cursor).join(""));
    const newText = updated.join("");
    if (!fitsDiffLimit(newText)) {
      throw new Error("The updated file cannot be shown in full");
    }
    return [{ type: "diff", oldText, newText, path: targetPath, _meta: metadata }];
  } catch (error) {
    if (!process.env.CODEX_ACP_JETBRAINS_PLUGIN) throw error;
    const fragments = patch.hunks.map((hunk) => hunkTexts(hunk.lines));
    const lines = patch.hunks.flatMap((hunk) => hunk.lines);
    return [{ type: "diff", path: targetPath,
      oldText: fragments.map((fragment) => fragment.oldText).join("\n"),
      newText: fragments.map((fragment) => fragment.newText).join("\n"),
      _meta: { ...metadata, partial: true, added: lines.filter((line) => line.startsWith("+")).length,
        removed: lines.filter((line) => line.startsWith("-")).length }
    }];
  }`);

  if (usesJetBrainsPlugin) {
    source = replaceOnce(source, '  async handleCommandExecution(params) {',
      `  async handleCommandExecution(params) {
    if (jetBrainsSettings.contextProfile?.commands === false && !params.networkApprovalContext) {
      return { decision: "cancel" };
    }`);
  }
  source = replaceOnce(source, `  async handleFileChange(params) {
    const decisions = fileChangeDecisionOptions();
    try {`, `  async handleFileChange(params) {
    if (jetBrainsSettings?.contextProfile?.patch === false) return { decision: "cancel" };
    const decisions = fileChangeDecisionOptions().filter(({ option }) => option.kind !== "allow_always");
    try {
      const item = this.permissionContext.fileChange(params.threadId, params.itemId);
      if (item?.changes.length !== 1) {
        logger.log("File approval requires exactly one file per apply_patch call");
        return { decision: "cancel" };
      }
      const preview = createPatchContent(item.changes[0], this.renderer.capabilities.diffPatchFormat);
      if (preview.length !== 1 || preview[0]._meta?.partial) {
        logger.log("Cancelled file approval because a complete diff is unavailable");
        return { decision: "cancel" };
      }`);

  source = replaceOnce(source, `        toolCall: this.renderer.renderPermissionToolCall(FileChangeReporter.permission(
          params,
          this.permissionContext.fileChange(params.threadId, params.itemId)
        )),`, `        toolCall: this.renderer.renderPermissionToolCall({
          ...FileChangeReporter.permission(params, item),
          result: preview
        }),`);
  return source + "\n" + sessionSupport + fileReferencesSupport;
}

const ollamaUnsupportedInput = new Set(['additional_tools', 'configuration_update']);

function prepareOllamaPatchRequest(request) {
  if (Array.isArray(request.input)) {
    const calls = new Set(request.input.filter((item) =>
      item?.type === 'custom_tool_call' && item.name === 'apply_patch').map((item) => item.call_id));
    request.input = request.input.map((item) => {
      if (!calls.has(item?.call_id)) return item;
      if (item.type === 'custom_tool_call' && item.name === 'apply_patch') {
        const { input, ...call } = item;
        return { ...call, type: 'function_call', arguments: JSON.stringify({ input }) };
      }
      if (item.type === 'custom_tool_call_output') return { ...item, type: 'function_call_output' };
      return item;
    });
  }

  if (!Array.isArray(request.tools)) return false;
  let hasApplyPatch = false;
  request.tools = request.tools.map((tool) => {
    if (tool?.type !== 'custom' || tool.name !== 'apply_patch') return tool;
    hasApplyPatch = true;
    return {
      type: 'function',
      name: tool.name,
      description: 'Apply a patch to one text file so the IDE can display the change and request approval.',
      parameters: {
        type: 'object',
        properties: {
          input: {
            type: 'string',
            description: 'The complete patch text. Start with *** Begin Patch, include one *** Add File:, *** Update File: or *** Delete File: section with a file path, then end with *** End Patch. Use @@ for update hunks, with space-prefixed context, - for removed lines and + for added lines.',
          },
        },
        required: ['input'],
        additionalProperties: false,
      },
    };
  });
  return hasApplyPatch;
}

function decodeOllamaPatchCall(item) {
  if (item?.type !== 'function_call' || item.name !== 'apply_patch') return item;
  const { arguments: args, ...call } = item;
  let input;
  try {
    input = JSON.parse(args)?.input;
  } catch {
    // Let the native tool report an invalid patch with its usual tool result.
  }
  return { ...call, type: 'custom_tool_call', input: typeof input === 'string' ? input : '' };
}

function translateOllamaPatchEvent(frame, patchItems) {
  const lines = frame.split(/\r?\n/);
  const data = lines.filter((line) => line.startsWith('data:')).map((line) => line.slice(5).trimStart()).join('\n');
  if (!data || data === '[DONE]') return frame;

  let event;
  try {
    event = JSON.parse(data);
  } catch {
    return frame;
  }
  if (event?.type === 'response.function_call_arguments.delta' || event?.type === 'response.function_call_arguments.done') {
    // Codex receives the complete freeform input in output_item.done.
    return patchItems.has(event.item_id) ? null : frame;
  }
  if (event?.type === 'response.output_item.added' || event?.type === 'response.output_item.done') {
    const item = decodeOllamaPatchCall(event.item);
    if (item === event.item) return frame;
    if (typeof item.id === 'string') patchItems.add(item.id);
    event.item = item;
  } else if (Array.isArray(event?.response?.output)) {
    const output = event.response.output.map(decodeOllamaPatchCall);
    if (output.every((item, index) => item === event.response.output[index])) return frame;
    event.response.output = output;
  } else {
    return frame;
  }
  return [...lines.filter((line) => !line.startsWith('data:')), 'data: ' + JSON.stringify(event)].join('\n');
}

async function* translateOllamaPatchStream(upstream) {
  const patchItems = new Set();
  const separator = /\r?\n\r?\n/;
  let pending = '';
  for await (const chunk of upstream) {
    pending += chunk;
    let boundary;
    while ((boundary = separator.exec(pending))) {
      const frame = translateOllamaPatchEvent(pending.slice(0, boundary.index), patchItems);
      pending = pending.slice(boundary.index + boundary[0].length);
      if (frame !== null) yield frame + '\n\n';
    }
  }
  if (pending) {
    const frame = translateOllamaPatchEvent(pending, patchItems);
    if (frame !== null) yield frame + '\n\n';
  }
}

function sendOllamaProxyError(response, status, message) {
  if (response.destroyed) return;
  if (response.headersSent) {
    response.destroy();
    return;
  }
  response.writeHead(status, { 'content-type': 'application/json' });
  response.end(JSON.stringify({ error: { message } }));
}

async function forwardOllamaRequest(incoming, response, baseUrl, prefix, routing) {
  const url = new URL(incoming.url, 'http://localhost');
  if (!url.pathname.startsWith(prefix + '/')) {
    sendOllamaProxyError(response, 404, 'Unknown Ollama route.');
    return;
  }

  const path = url.pathname.slice(prefix.length);
  const target = new URL(baseUrl);
  target.pathname = target.pathname.replace(/\/+$/, '') + path;
  target.search = url.search;
  const headers = { ...incoming.headers };
  delete headers.host;
  delete headers.connection;

  let body;
  let recordedRequest;
  let translatePatchResponse = false;
  if (incoming.method === 'POST' && (path === '/responses' || path === '/responses/compact')) {
    const request = await readJson(incoming);
    const modelRequestedByCodex = typeof request.model === 'string' ? request.model : null;
    if (typeof request.model === 'string' && !routing.models.has(request.model)) {
      const model = routing.models.has(routing.selectedModel) ? routing.selectedModel : routing.defaultModel;
      if (model) {
        request.model = model;
        delete request.reasoning;
      }
    }
    if (Array.isArray(request.input)) {
      request.input = request.input.filter((item) => !ollamaUnsupportedInput.has(item?.type));
    }
    const settings = process[Symbol.for(jetBrainsSettingsKey)];
    const previewBody = settings?.capture && path === '/responses' && !promptPurpose(request)
      ? JSON.stringify(request) : null;
    applyOllamaContext(request, routing.contextProfile);
    const hasApplyPatch = prepareOllamaPatchRequest(request);
    translatePatchResponse = path === '/responses' && hasApplyPatch;
    const capturing = process[Symbol.for(jetBrainsSettingsKey)]?.capture;
    if (translatePatchResponse || capturing) headers['accept-encoding'] = 'identity';
    body = JSON.stringify(request);
    recordedRequest = recordOllamaRequest(request, body, target, path, modelRequestedByCodex, routing);
    if (previewBody && recordedRequest) {
      settings.previewSource = Buffer.byteLength(previewBody) <= maxRecordedRequestBytes && recordedRequest.body
        ? { id: recordedRequest.id, body: previewBody } : null;
    }
    delete headers['transfer-encoding'];
    headers['content-length'] = Buffer.byteLength(body);
  }
  if (response.destroyed) return;

  const send = target.protocol === 'https:' ? requestHttps : requestHttp;
  const upstream = send(target, { method: incoming.method, headers }, (reply) => {
    const sse = reply.headers['content-type']?.startsWith('text/event-stream');
    const encoding = reply.headers['content-encoding'];
    const readable = !encoding || encoding === 'identity';
    const translate = translatePatchResponse && sse && readable;
    if (recordedRequest) {
      recordedRequest.httpStatus = reply.statusCode;
      recordedRequest.receivedAt = Date.now();
      recordedRequest.status = reply.statusCode >= 400 ? 'Failed' : 'Receiving';
    }
    const replyHeaders = { ...reply.headers };
    if (translate) {
      delete replyHeaders['content-length'];
      reply.setEncoding('utf8');
    }
    response.writeHead(reply.statusCode, replyHeaders);
    let stream = recordedRequest && readable
      ? recordOllamaResponse(reply, recordedRequest, sse) : reply;
    if (recordedRequest && stream === reply) {
      reply.once('end', () => {
        recordedRequest.receivedAt = Date.now();
        recordedRequest.status = reply.statusCode >= 400 ? 'Failed' : 'Completed';
      });
      reply.once('aborted', () => { recordedRequest.status = 'Cancelled'; });
    }
    if (translate) stream = translateOllamaPatchStream(stream);
    void pipeline(stream, response).catch(() => response.destroy());
  });
  if (recordedRequest) recordedRequest.network = {
    method: upstream.method,
    url: visibleUrl(target),
    headers: visibleHeaders(upstream.getHeaders()),
  };
  response.once('close', () => upstream.destroy());
  upstream.once('error', () => {
    if (recordedRequest && recordedRequest.receivedAt === null) {
      recordedRequest.status = response.destroyed ? 'Cancelled' : 'Failed';
    }
    sendOllamaProxyError(response, 502, 'Could not reach Ollama.');
  });
  if (body === undefined) {
    incoming.once('error', () => upstream.destroy());
    incoming.pipe(upstream);
  } else {
    upstream.end(body);
  }
}

async function loadOllamaModels(baseUrl, routing) {
  const url = new URL(baseUrl);
  url.pathname = url.pathname.replace(/\/+$/, '') + '/models';
  const [response, tags] = await Promise.all([
    fetch(url, { signal: AbortSignal.timeout(5000) }),
    routing.ollamaRead('/api/tags', 'GET').catch(() => null),
  ]);
  if (!response.ok) throw new Error('HTTP ' + response.status);
  const { data } = await response.json();
  if (!Array.isArray(data)) throw new Error('Invalid model list');
  const ids = [...new Set(data.map((entry) => entry?.id).filter((id) => typeof id === 'string' && id.trim()))].sort();
  if (!ids.length) throw new Error('No models are available. Add a model in Ollama and choose Ollama again.');

  const preferred = process.env.CODEX_ACP_PREFERRED_MODEL;
  routing.models = new Set(ids);
  routing.defaultModel = routing.models.has(preferred) ? preferred : ids[0];
  const installed = new Map((Array.isArray(tags?.models) ? tags.models : [])
    .map((model) => [model?.model ?? model?.name, model]));
  return Promise.all(ids.map(async (id) => {
    const details = await routing.modelDetails(id);
    const tag = installed.get(id);
    const host = tag?.remote_host || details?.remote_host;
    const model = tag?.remote_model || details?.remote_model;
    if (baseUrl.origin === 'https://ollama.com' || host === 'https://ollama.com' || host === 'https://ollama.com:443') {
      routing.modelBilling.set(id, { ollamaCloudModel: model || id });
    } else if ((tag || details) && !host && !model && !/[:-]cloud$/i.test(id)) {
      routing.modelBilling.set(id, { ollamaLocalModel: true });
    }
    return {
      id,
      model: id,
      displayName: id,
      description: '',
      supportedReasoningEfforts: [],
      defaultReasoningEffort: 'none',
      inputModalities: details?.capabilities?.includes('vision') ? ['text', 'image'] : ['text'],
      contextLength: modelContextLength(details),
      isDefault: id === routing.defaultModel,
    };
  }));
}

async function createOllamaModelCatalog(bridgeUrl, models, configuredPath) {
  const cli = process.env.CODEX_PATH;
  const args = ['debug', 'models', '--bundled'];
  if (!cli) args.unshift(createRequire(bridgeUrl).resolve('@openai/codex/bin/codex.js'));
  const { stdout } = await promisify(execFile)(cli || process.execPath, args, { timeout: 5000, windowsHide: true });
  const bundled = JSON.parse(stdout);
  const template = bundled.models.find((model) => model.apply_patch_tool_type === 'freeform');
  if (!template) throw new Error('This Codex CLI does not provide freeform apply_patch metadata.');
  const catalog = configuredPath ? JSON.parse(await readFile(configuredPath, 'utf8')) : bundled;
  const entries = new Map(catalog.models.map((entry) => [entry.slug, entry]));
  for (const model of models) {
    const configured = entries.get(model.id);
    const defaultWindow = configured?.context_window ?? 272000;
    const maximum = model.contextLength ?? configured?.max_context_window ?? defaultWindow;
    const requestedWindow = contextProfile?.window === 'maximum' ? maximum :
      tokenLimit(contextProfile?.window) ?? defaultWindow;
    const entry = {
      ...template,
      ...configured,
      slug: model.id,
      display_name: model.displayName,
      description: null,
      model_messages: null,
      default_reasoning_level: null,
      supported_reasoning_levels: [],
      supports_reasoning_effort_updates: false,
      additional_speed_tiers: [],
      service_tiers: [],
      availability_nux: null,
      upgrade: null,
      apply_patch_tool_type: 'freeform',
      experimental_supported_tools: [],
      supports_search_tool: false,
      use_responses_lite: false,
      input_modalities: model.inputModalities,
      context_window: contextProfile ? Math.min(requestedWindow, maximum) : defaultWindow,
      max_context_window: contextProfile ? maximum : configured?.max_context_window ?? defaultWindow,
      effective_context_window_percent: configured?.effective_context_window_percent ?? 95,
    };
    delete entry.tool_mode;
    entries.set(model.id, entry);
  }
  const directory = mkdtempSync(join(tmpdir(), 'codex-acp-ollama-'));
  process.once('exit', () => rmSync(directory, { recursive: true, force: true }));
  const path = join(directory, 'models.json');
  writeFileSync(path, JSON.stringify({ ...catalog, models: [...entries.values()] }));
  return path;
}

async function configureOllamaCompatibility(bridgeUrl) {
  const port = process.env.CODEX_OSS_PORT || '11434';
  const baseUrl = new URL(process.env.CODEX_OSS_BASE_URL || `http://localhost:${port}/v1`);
  const modelDetailsUrl = new URL(baseUrl);
  const apiPath = baseUrl.pathname.replace(/\/+$/, '').replace(/\/v1$/, '');
  modelDetailsUrl.pathname = `${apiPath}/api/show`;
  const prefix = '/' + randomUUID();
  const routing = {
    models: new Set(),
    modelBilling: new Map(),
    defaultModel: null,
    selectedModel: null,
    catalogPath: null,
    modelOptions: [],
    setupError: null,
    contextProfile,
    contextLength: modelContextLength,
    apiRoot: modelDetailsUrl.origin + apiPath,
    async ollamaRead(path, method = "POST", body) {
      const response = await fetch(new URL(path, modelDetailsUrl), {
        method,
        headers: body ? { 'content-type': 'application/json' } : undefined,
        body: body ? JSON.stringify(body) : undefined,
        signal: AbortSignal.timeout(5000),
      });
      if (!response.ok) throw new Error("Ollama HTTP " + response.status);
      return await response.json();
    },
    async modelDetails(model) {
      try {
        return await routing.ollamaRead("/api/show", "POST", { model });
      } catch {
        return null;
      }
    },
  };
  process[Symbol.for(ollamaRoutingKey)] = routing;
  const server = createServer((incoming, response) => {
    void forwardOllamaRequest(incoming, response, baseUrl, prefix, routing)
      .catch(() => sendOllamaProxyError(response, 400, 'Could not convert the request for Ollama.'));
  });
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  server.unref();
  process.env.CODEX_OSS_BASE_URL = `http://127.0.0.1:${server.address().port}${prefix}`;

  const config = JSON.parse(process.env.CODEX_CONFIG || '{}');
  try {
    routing.modelOptions = await loadOllamaModels(baseUrl, routing);
    routing.catalogPath = await createOllamaModelCatalog(bridgeUrl, routing.modelOptions, config.model_catalog_json);
  } catch (error) {
    routing.setupError = 'Could not configure Ollama models: ' + error.message;
  }
  process.env.CODEX_CONFIG = JSON.stringify({
    ...config,
    ...(routing.catalogPath && { model_catalog_json: routing.catalogPath }),
    features: {
      ...config.features,
      code_mode: false,
      code_mode_only: false,
      incremental_tools: false,
      incremental_tools_legacy: false,
      incremental_tools_legacy_gcp: false,
    },
  });
}

async function runLauncher() {
  const bridgeUrl = import.meta.resolve('@agentclientprotocol/codex-acp');
  process.argv[1] = fileURLToPath(bridgeUrl);

  if (process.argv[2] !== 'cli') {
    if (process.env.CODEX_ACP_JETBRAINS_PLUGIN === '1') {
      delete process.env.CODEX_ACP_JETBRAINS_CONTEXT;
      const settings = createJetBrainsSettings();
      process[Symbol.for(jetBrainsSettingsKey)] = settings;
      settings.listTraceRequests = () => listTraceRequestSummaries(settings);
      settings.readRequest = (id, view) => readRecordedRequest(settings, id, view);
      settings.requestExample = (id, draft) => requestExample(settings, id, draft);
      if (settings.capture && process.env.CODEX_ACP_JETBRAINS_OLLAMA !== '1') {
        const managedTraceRoot = process.env.CODEX_ACP_JETBRAINS_TRACE_ROOT;
        const directory = managedTraceRoot || mkdtempSync(join(tmpdir(), 'codex-acp-trace-'));
        if (!managedTraceRoot) process.once('exit', () => rmSync(directory, { recursive: true, force: true }));
        settings.traceRoot = directory;
        process.env.CODEX_ROLLOUT_TRACE_ROOT = directory;
      }
    }
    if (process.env.CODEX_ACP_JETBRAINS_PLUGIN === '1' && process.env.CODEX_ACP_JETBRAINS_OLLAMA === '1') {
      await configureOllamaCompatibility(bridgeUrl);
    }
    registerHooks({
      load(url, context, nextLoad) {
        const loaded = nextLoad(url, context);
        if (url !== bridgeUrl) return loaded;
        return { ...loaded, source: patchBridge(Buffer.from(loaded.source).toString('utf8')) };
      },
    });
  }

  await import(bridgeUrl);
}

if (import.meta.main ?? (process.argv[1] && realpathSync(process.argv[1]) === realpathSync(launcherPath))) {
  await runLauncher();
}
