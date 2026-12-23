package io.github.prapeller.codexacp;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

final class AcpScreenshotEditor {
    private static final Color ACCENT = new Color(113, 54, 177);
    private static final int HANDLE = 5;

    private enum Tool {
        MOVE("Move selection"), PEN("Pencil"), LINE("Line"), ARROW("Arrow"),
        RECTANGLE("Rectangle"), FILL("Filled rectangle"), ELLIPSE("Ellipse"),
        TEXT("Text"), PIXELS("Pixelate");

        final String label;

        Tool(String label) {
            this.label = label;
        }
    }

    record Screen(GraphicsConfiguration configuration, BufferedImage image, Rectangle bounds) {
        Point toDesktop(Point point) {
            Rectangle awt = configuration.getBounds();
            return new Point(point.x - awt.x + bounds.x, point.y - awt.y + bounds.y);
        }
    }

    private record Mark(Tool tool, Color color, List<Point> points, String text) {
        void paint(Graphics2D graphics) {
            Point start = points.getFirst();
            Point end = points.getLast();
            Rectangle box = between(start, end);
            graphics.setColor(color);
            switch (tool) {
                case PEN -> {
                    if (points.size() == 1) {
                        graphics.fillOval(start.x - 1, start.y - 1, 3, 3);
                    } else {
                        var path = new Path2D.Double();
                        path.moveTo(start.x, start.y);
                        points.forEach(point -> path.lineTo(point.x, point.y));
                        graphics.draw(path);
                    }
                }
                case LINE -> graphics.drawLine(start.x, start.y, end.x, end.y);
                case ARROW -> {
                    graphics.drawLine(start.x, start.y, end.x, end.y);
                    double angle = Math.atan2(end.y - start.y, end.x - start.x);
                    for (double offset : new double[]{-0.55, 0.55}) {
                        graphics.draw(new Line2D.Double(end.x, end.y,
                                end.x - 13 * Math.cos(angle + offset),
                                end.y - 13 * Math.sin(angle + offset)));
                    }
                }
                case RECTANGLE -> graphics.draw(box);
                case FILL -> graphics.fill(box);
                case ELLIPSE -> graphics.draw(new Ellipse2D.Double(box.x, box.y, box.width, box.height));
                case TEXT -> graphics.drawString(text, start.x, start.y + graphics.getFontMetrics().getAscent());
                default -> { }
            }
        }
    }

    private final List<Screen> screens;
    private final List<Surface> surfaces = new ArrayList<>();
    private final List<Mark> marks = new ArrayList<>();
    private final Consumer<BufferedImage> attach;
    private final Runnable finished;
    private final JPanel toolbar = new JPanel(new FlowLayout(FlowLayout.LEADING, 3, 3));
    private final JPanel drawingTools = new JPanel(new GridLayout(0, 1, 0, 4));
    private final JButton undo = iconButton("↶", "Undo");
    private final JButton redo = iconButton("↷", "Redo");
    private final JLabel dimensions = new JLabel();
    private final List<Point> points = new ArrayList<>();
    private Rectangle selection = new Rectangle();
    private Rectangle initialSelection;
    private Point anchor;
    private int resizeX;
    private int resizeY;
    private boolean selecting;
    private int history;
    private Tool tool = Tool.MOVE;
    private Color color = Color.RED;
    private BufferedImage preview;
    private boolean closed;
    private final BiConsumer<Rectangle, Boolean> record;
    private boolean microphoneEnabled = true;

    static List<Screen> capture(boolean video) throws AWTException, IOException {
        var screens = new ArrayList<Screen>();
        for (GraphicsDevice device : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            var configuration = device.getDefaultConfiguration();
            Rectangle bounds = new Rectangle(configuration.getBounds());
            if (!video && AcpVideo.isX11()) {
                // X11 reports monitor origins in framebuffer pixels but sizes in AWT units.
                // Keep the windows in AWT coordinates and join the stills in logical units.
                var transform = configuration.getDefaultTransform();
                bounds.setLocation((int) Math.round(bounds.x / transform.getScaleX()),
                        (int) Math.round(bounds.y / transform.getScaleY()));
            }
            screens.add(new Screen(configuration, AcpVideo.snapshot(device, video), bounds));
        }
        return screens;
    }

    static AcpScreenshotEditor open(List<Screen> screens, Consumer<BufferedImage> attach, Runnable finished) {
        return open(new AcpScreenshotEditor(screens, attach, finished, null));
    }

    static AcpScreenshotEditor selectRecordingArea(List<Screen> screens, BiConsumer<Rectangle, Boolean> record,
                                                    Runnable finished) {
        return open(new AcpScreenshotEditor(screens, null, finished, record));
    }

    private static AcpScreenshotEditor open(AcpScreenshotEditor editor) {
        try {
            editor.show();
            return editor;
        } catch (RuntimeException failure) {
            editor.close();
            throw failure;
        }
    }

    private AcpScreenshotEditor(List<Screen> screens, Consumer<BufferedImage> attach, Runnable finished,
                                BiConsumer<Rectangle, Boolean> record) {
        this.screens = screens;
        this.attach = attach;
        this.finished = finished;
        this.record = record;
        if (record != null) {
            toolbar.setOpaque(false);
            var microphone = iconButton("mic", "Turn microphone off");
            microphone.addActionListener(event -> {
                microphoneEnabled = !microphoneEnabled;
                microphone.repaint();
                String label = microphoneEnabled ? "Turn microphone off" : "Turn microphone on";
                AcpTooltip.set(microphone, label);
                microphone.getAccessibleContext().setAccessibleName(label);
            });
            toolbar.add(microphone);
            var start = iconButton("video", "Start recording · Enter");
            AcpTooltip.set(start, "Start recording · Enter\n" + ChatGptDictation.VIDEO_AUDIO_HINT);
            start.addActionListener(event -> complete());
            toolbar.add(start);
            actionIcon("×", "Cancel · Esc", this::close);
            styleDimensions();
            toolbar.add(dimensions);
            return;
        }
        toolbar.setOpaque(false);
        drawingTools.setOpaque(false);
        for (Tool option : Tool.values()) {
            String glyph = switch (option) {
                case MOVE -> "✥";
                case PEN -> "✎";
                case LINE -> "╱";
                case ARROW -> "↗";
                case RECTANGLE -> "□";
                case FILL -> "■";
                case ELLIPSE -> "○";
                case TEXT -> "T";
                case PIXELS -> "▦";
            };
            var button = iconButton(glyph, option.label);
            button.setSelected(option == tool);
            button.addActionListener(event -> {
                tool = option;
                for (Component component : drawingTools.getComponents()) {
                    if (component instanceof JButton control) control.setSelected(control == button);
                }
            });
            drawingTools.add(button);
        }
        var palette = iconButton("◐", "Annotation color");
        palette.addActionListener(event -> {
            Color chosen = JColorChooser.showDialog(toolbar, "Annotation Color", color);
            if (chosen != null) {
                color = chosen;
                palette.putClientProperty("annotationColor", color);
                palette.repaint();
            }
        });
        palette.putClientProperty("annotationColor", color);
        drawingTools.add(palette);
        undo.addActionListener(event -> undo());
        redo.addActionListener(event -> redo());
        toolbar.add(undo);
        toolbar.add(redo);
        actionIcon("▣", "Copy · Ctrl/Cmd+C", this::copy);
        actionIcon("save", "Save PNG · Ctrl/Cmd+S", this::save);
        actionIcon("camera", "Take screenshot · Enter", this::complete);
        actionIcon("×", "Cancel · Esc", this::close);
        styleDimensions();
        toolbar.add(dimensions);
    }

    private void styleDimensions() {
        dimensions.setForeground(Color.WHITE);
        dimensions.setBackground(ACCENT);
        dimensions.setOpaque(true);
        dimensions.setBorder(BorderFactory.createEmptyBorder(5, 8, 5, 8));
    }

    private void actionIcon(String glyph, String label, Runnable action) {
        var control = iconButton(glyph, label);
        control.addActionListener(event -> action.run());
        toolbar.add(control);
    }

    private JButton iconButton(String glyph, String label) {
        return iconButton(glyph, label, this);
    }

    static JButton recordingControl(boolean stop) {
        var button = iconButton(stop ? "stop" : "×", stop ? "Stop recording" : "Cancel recording · Esc", null);
        if (stop) AcpTooltip.set(button, "Stop recording\n" + ChatGptDictation.VIDEO_AUDIO_HINT);
        return button;
    }

    private static JButton iconButton(String glyph, String label, AcpScreenshotEditor editor) {
        boolean vector = switch (glyph) {
            case "╱", "↗", "save", "camera", "video", "mic", "stop" -> true;
            default -> false;
        };
        var button = new JButton() {
            @Override protected void paintComponent(Graphics graphics) {
                var circle = (Graphics2D) graphics.create();
                try {
                    circle.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    boolean videoIdle = "video".equals(glyph) && isEnabled() && !getModel().isRollover();
                    Color background = isSelected() || getModel().isRollover() ? ACCENT.brighter() : ACCENT;
                    if (videoIdle) background = com.intellij.ui.ColorUtil.mix(ACCENT, ACCENT.brighter(), 0.5);
                    circle.setColor(isEnabled() ? background : new Color(88, 75, 99));
                    circle.fillOval(1, 1, getWidth() - 2, getHeight() - 2);
                    if (videoIdle || isSelected() || isFocusOwner()) {
                        circle.setColor(videoIdle ? new Color(255, 255, 255, 128) : Color.WHITE);
                        circle.drawOval(3, 3, getWidth() - 7, getHeight() - 7);
                    }
                    if (getClientProperty("annotationColor") instanceof Color swatch) {
                        circle.setColor(swatch);
                        circle.fillOval(getWidth() - 11, getHeight() - 11, 6, 6);
                    }
                    circle.setColor(isEnabled() ? Color.WHITE : new Color(195, 183, 206));
                    if (vector) {
                        circle.translate((getWidth() - 20) / 2.0, (getHeight() - 20) / 2.0);
                        paintToolbarIcon(circle, glyph);
                        if ("mic".equals(glyph) && editor != null && !editor.microphoneEnabled) {
                            circle.drawLine(3, 17, 17, 3);
                        }
                    } else {
                        circle.setFont(getFont());
                        var shape = circle.getFont().createGlyphVector(circle.getFontRenderContext(), glyph).getOutline();
                        Rectangle2D ink = shape.getBounds2D();
                        circle.translate(getWidth() / 2.0 - ink.getCenterX(), getHeight() / 2.0 - ink.getCenterY());
                        circle.fill(shape);
                    }
                } finally {
                    circle.dispose();
                }
            }

            @Override public boolean contains(int x, int y) {
                return new Ellipse2D.Double(1, 1, getWidth() - 2, getHeight() - 2).contains(x, y);
            }
        };
        button.setPreferredSize(new Dimension(36, 36));
        button.setMargin(new Insets(0, 0, 0, 0));
        button.setBorderPainted(false);
        button.setFocusPainted(false);
        button.setContentAreaFilled(false);
        button.setOpaque(false);
        button.setForeground(Color.WHITE);
        button.setFont(new Font(Font.DIALOG, Font.PLAIN, 22));
        AcpTooltip.set(button, label);
        button.getAccessibleContext().setAccessibleName(label);
        return button;
    }

    private static void paintToolbarIcon(Graphics2D graphics, String glyph) {
        graphics.setStroke(new BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        switch (glyph) {
            case "stop" -> graphics.fillRoundRect(4, 4, 12, 12, 2, 2);
            case "╱" -> graphics.drawLine(4, 16, 16, 4);
            case "↗" -> {
                graphics.drawLine(4, 16, 16, 4);
                graphics.drawPolyline(new int[]{9, 16, 16}, new int[]{4, 4, 11}, 3);
            }
            case "save" -> {
                graphics.drawPolygon(new int[]{3, 14, 17, 17, 3}, new int[]{3, 3, 6, 17, 17}, 5);
                graphics.drawPolyline(new int[]{6, 6, 13, 13}, new int[]{3, 8, 8, 3}, 4);
                graphics.drawPolyline(new int[]{6, 6, 14, 14}, new int[]{17, 12, 12, 17}, 4);
            }
            case "camera" -> {
                graphics.drawRoundRect(2, 6, 16, 11, 3, 3);
                graphics.drawPolyline(new int[]{6, 8, 12, 14}, new int[]{6, 3, 3, 6}, 4);
                graphics.drawOval(7, 8, 6, 6);
            }
            case "video" -> {
                graphics.drawRoundRect(2, 5, 11, 10, 3, 3);
                graphics.drawPolygon(new int[]{13, 18, 18, 13}, new int[]{8, 5, 15, 12}, 4);
            }
            case "mic" -> {
                graphics.drawRoundRect(7, 2, 6, 11, 6, 6);
                graphics.drawArc(4, 5, 12, 11, 180, 180);
                graphics.drawLine(10, 16, 10, 19);
                graphics.drawLine(7, 19, 13, 19);
            }
        }
    }

    private void show() {
        for (Screen screen : screens) surfaces.add(new Surface(screen));
        for (Surface surface : surfaces) {
            var device = surface.screen.configuration.getDevice();
            if (com.intellij.openapi.util.SystemInfo.isLinux && device.isFullScreenSupported()
                    && device.getFullScreenWindow() == null) {
                device.setFullScreenWindow(surface.window);
            } else {
                surface.window.setVisible(true);
            }
        }
        Point pointer = MouseInfo.getPointerInfo().getLocation();
        for (Surface surface : surfaces) {
            if (surface.screen.configuration.getBounds().contains(pointer)) surface.window.requestFocus();
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        for (Surface surface : surfaces) {
            var device = surface.screen.configuration.getDevice();
            if (device.getFullScreenWindow() == surface.window) device.setFullScreenWindow(null);
            surface.window.dispose();
        }
        surfaces.clear();
        screens.clear();
        preview = null;
        finished.run();
    }

    private final class Surface extends JPanel {
        final Screen screen;
        final JFrame window;

        Surface(Screen screen) {
            this.screen = screen;
            window = new JFrame(screen.configuration);
            window.setUndecorated(true);
            window.setType(Window.Type.NORMAL);
            window.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
            window.addWindowListener(new WindowAdapter() {
                @Override public void windowClosing(WindowEvent event) {
                    close();
                }
            });
            window.setAlwaysOnTop(true);
            window.setContentPane(this);
            window.setBounds(screen.configuration.getBounds());
            window.addComponentListener(new ComponentAdapter() {
                @Override public void componentMoved(ComponentEvent event) {
                    if (!closed && isShowing()) refresh();
                }
            });
            setLayout(null);
            setFocusable(true);
            setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
            window.addWindowFocusListener(new WindowAdapter() {
                @Override public void windowGainedFocus(WindowEvent event) {
                    requestFocusInWindow();
                }
            });
            var mouse = new MouseAdapter() {
                @Override public void mouseMoved(MouseEvent event) {
                    updateCursor(desktopPoint(event));
                }

                @Override public void mousePressed(MouseEvent event) {
                    if (SwingUtilities.isLeftMouseButton(event)) {
                        requestFocusInWindow();
                        begin(desktopPoint(event));
                    }
                }

                @Override public void mouseDragged(MouseEvent event) {
                    drag(desktopPoint(event), event.isShiftDown());
                }

                @Override public void mouseReleased(MouseEvent event) {
                    if (SwingUtilities.isLeftMouseButton(event) && anchor != null) {
                        Point point = desktopPoint(event);
                        end(point, event.isShiftDown());
                        updateCursor(point);
                    }
                }
            };
            addMouseListener(mouse);
            addMouseMotionListener(mouse);
            int menu = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
            bind(KeyEvent.VK_ESCAPE, 0, "cancel", AcpScreenshotEditor.this::close);
            bind(KeyEvent.VK_ENTER, 0, "complete", AcpScreenshotEditor.this::complete);
            if (record != null) return;
            bind(KeyEvent.VK_C, menu, "copy", AcpScreenshotEditor.this::copy);
            bind(KeyEvent.VK_S, menu, "save", AcpScreenshotEditor.this::save);
            bind(KeyEvent.VK_Z, menu, "undo", AcpScreenshotEditor.this::undo);
            bind(KeyEvent.VK_Y, menu, "redo", AcpScreenshotEditor.this::redo);
            bind(KeyEvent.VK_Z, menu | InputEvent.SHIFT_DOWN_MASK, "redo", AcpScreenshotEditor.this::redo);
        }

        private Point desktopPoint(MouseEvent event) {
            Point location = event.getLocationOnScreen();
            // Drag events stay on the original surface even after crossing to another monitor.
            for (Screen target : screens) {
                if (target.configuration.getBounds().contains(location)) return target.toDesktop(location);
            }
            return screen.toDesktop(location);
        }

        private void updateCursor(Point point) {
            int x = horizontalEdge(point);
            int y = verticalEdge(point);
            int type;
            if (x != 0 && y != 0) {
                type = x == y ? Cursor.NW_RESIZE_CURSOR : Cursor.NE_RESIZE_CURSOR;
            } else if (x != 0) {
                type = Cursor.E_RESIZE_CURSOR;
            } else if (y != 0) {
                type = Cursor.N_RESIZE_CURSOR;
            } else {
                type = tool == Tool.MOVE && selection.contains(point)
                        ? Cursor.MOVE_CURSOR : Cursor.CROSSHAIR_CURSOR;
            }
            setCursor(Cursor.getPredefinedCursor(type));
        }

        private void bind(int key, int modifiers, String name, Runnable action) {
            getInputMap(WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke(key, modifiers), name);
            getActionMap().put(name, new AbstractAction() {
                @Override public void actionPerformed(ActionEvent event) {
                    if (anchor == null) action.run();
                }
            });
        }

        private Rectangle desktopBounds() {
            if (!isShowing()) return screen.bounds();
            return new Rectangle(screen.toDesktop(getLocationOnScreen()), getSize()).intersection(screen.bounds());
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            var view = (Graphics2D) graphics.create();
            Rectangle bounds = screen.bounds();
            try {
                // A window manager may inset the overlay to leave space for the desktop panels.
                Point origin = isShowing() ? screen.toDesktop(getLocationOnScreen()) : bounds.getLocation();
                view.translate(-origin.x, -origin.y);
                view.drawImage(screen.image, bounds.x, bounds.y, bounds.width, bounds.height, null);
                view.setColor(new Color(0, 0, 0, 166));
                var shade = new Area(bounds);
                shade.subtract(new Area(selection));
                view.fill(shade);
                if (selection.isEmpty()) return;
                if (preview != null) {
                    view.drawImage(preview, selection.x, selection.y, selection.width, selection.height, null);
                }
                view.setColor(ACCENT);
                view.drawRect(selection.x, selection.y, selection.width, selection.height);
                for (int x : new int[]{selection.x, selection.x + selection.width / 2, selection.x + selection.width}) {
                    for (int y : new int[]{selection.y, selection.y + selection.height / 2, selection.y + selection.height}) {
                        if (x != selection.x + selection.width / 2 || y != selection.y + selection.height / 2) {
                            view.fillOval(x - HANDLE, y - HANDLE, 2 * HANDLE, 2 * HANDLE);
                        }
                    }
                }
            } finally {
                view.dispose();
            }
        }
    }

    private void begin(Point point) {
        anchor = point;
        initialSelection = new Rectangle(selection);
        resizeX = horizontalEdge(point);
        resizeY = verticalEdge(point);
        selecting = selection.isEmpty() || (resizeX == 0 && resizeY == 0 && !selection.contains(point));
        if (selecting) selection = between(point, point);
        if (!selecting && resizeX == 0 && resizeY == 0 && tool != Tool.MOVE) points.add(point);
        refresh();
    }

    private int horizontalEdge(Point point) {
        if (selection.isEmpty() || point.y < selection.y - HANDLE
                || point.y > selection.y + selection.height + HANDLE) return 0;
        return edge(point.x, selection.x, selection.x + selection.width);
    }

    private int verticalEdge(Point point) {
        if (selection.isEmpty() || point.x < selection.x - HANDLE
                || point.x > selection.x + selection.width + HANDLE) return 0;
        return edge(point.y, selection.y, selection.y + selection.height);
    }

    private static int edge(int position, int minimum, int maximum) {
        if (Math.abs(position - minimum) <= HANDLE) return -1;
        if (Math.abs(position - maximum) <= HANDLE) return 1;
        return 0;
    }

    private void drag(Point point, boolean constrain) {
        if (anchor == null) return;
        int dx = point.x - anchor.x;
        int dy = point.y - anchor.y;
        if (selecting) {
            selection = between(anchor, point);
        } else if (resizeX != 0 || resizeY != 0) {
            int left = initialSelection.x;
            int top = initialSelection.y;
            int right = left + initialSelection.width;
            int bottom = top + initialSelection.height;
            selection = between(new Point(left + (resizeX < 0 ? dx : 0), top + (resizeY < 0 ? dy : 0)),
                    new Point(right + (resizeX > 0 ? dx : 0), bottom + (resizeY > 0 ? dy : 0)));
        } else if (tool == Tool.MOVE) {
            selection.setLocation(initialSelection.x + dx, initialSelection.y + dy);
        } else if (tool != Tool.TEXT) {
            if (tool != Tool.PEN && points.size() > 1) points.removeLast();
            points.add(constrain ? constrained(point) : point);
        }
        refresh();
    }

    private Point constrained(Point point) {
        int dx = point.x - anchor.x;
        int dy = point.y - anchor.y;
        if (tool == Tool.LINE || tool == Tool.ARROW) {
            double step = Math.PI / 4;
            double angle = Math.round(Math.atan2(dy, dx) / step) * step;
            double length = Math.hypot(dx, dy);
            return new Point(anchor.x + (int) Math.round(length * Math.cos(angle)),
                    anchor.y + (int) Math.round(length * Math.sin(angle)));
        }
        if (tool == Tool.RECTANGLE || tool == Tool.FILL || tool == Tool.ELLIPSE) {
            int side = Math.max(Math.abs(dx), Math.abs(dy));
            return new Point(anchor.x + (dx < 0 ? -side : side), anchor.y + (dy < 0 ? -side : side));
        }
        return point;
    }

    private void end(Point point, boolean constrain) {
        if (!point.equals(anchor) || !selecting) drag(point, constrain);
        if (selection.isEmpty()) selection = initialSelection;
        if (!points.isEmpty()) {
            String content = tool == Tool.TEXT ? JOptionPane.showInputDialog(toolbar, "Annotation text") : "";
            if (content != null && (tool != Tool.TEXT || !content.isBlank())) {
                marks.subList(history, marks.size()).clear();
                marks.add(new Mark(tool, color, List.copyOf(points), content));
                history++;
            }
        }
        points.clear();
        anchor = null;
        refresh();
    }

    private static Rectangle between(Point first, Point second) {
        return new Rectangle(Math.min(first.x, second.x), Math.min(first.y, second.y),
                Math.abs(first.x - second.x), Math.abs(first.y - second.y));
    }

    private void undo() {
        if (history > 0) {
            history--;
            refresh();
        }
    }

    private void redo() {
        if (history < marks.size()) {
            history++;
            refresh();
        }
    }

    private void refresh() {
        preview = selection.isEmpty() || (history == 0 && points.isEmpty()) ? null : render(true);
        surfaces.forEach(Surface::repaint);
        toolbar.setVisible(anchor == null && !selection.isEmpty());
        drawingTools.setVisible(record == null && toolbar.isVisible());
        if (!toolbar.isVisible()) return;
        undo.setEnabled(history > 0);
        redo.setEnabled(history < marks.size());
        double scale = scale();
        dimensions.setText((int) Math.ceil(selection.width * scale) + " × "
                + (int) Math.ceil(selection.height * scale));
        Surface host = surfaces.stream().max(java.util.Comparator.comparingLong(surface -> {
            Rectangle overlap = selection.intersection(surface.desktopBounds());
            return overlap.isEmpty() ? 0 : (long) overlap.width * overlap.height;
        })).orElseThrow();
        if (toolbar.getParent() != host) host.add(toolbar);
        Rectangle bounds = host.desktopBounds();
        int width = Math.min(toolbar.getPreferredSize().width, bounds.width);
        int height = toolbar.getPreferredSize().height;
        int rows = 1;
        int used = 3;
        for (Component component : toolbar.getComponents()) {
            int required = component.getPreferredSize().width + 3;
            if (used + required > width) {
                rows++;
                used = 3;
            }
            used += required;
        }
        height *= rows;
        int dimensionsOffset = record == null ? 0 : (dimensions.getPreferredSize().width + 3) / 2;
        int x = Math.clamp(selection.x - bounds.x + (selection.width - width) / 2 + dimensionsOffset,
                0, bounds.width - width);
        int y = selection.y + selection.height - bounds.y + 8;
        if (y + height > bounds.height) {
            y = selection.y - bounds.y - height - 8;
            if (y < 0) y = selection.y + selection.height - bounds.y - height - 8;
        }
        toolbar.setBounds(x, Math.clamp(y, 0, Math.max(0, bounds.height - height)), width, height);
        toolbar.revalidate();
        if (drawingTools.isVisible()) placeDrawingTools(host, bounds);
    }

    private void placeDrawingTools(Surface host, Rectangle bounds) {
        if (drawingTools.getParent() != host) host.add(drawingTools);
        int count = drawingTools.getComponentCount();
        int rows = Math.max(1, Math.min(count, (bounds.height + 4) / 40));
        int columns = (count + rows - 1) / rows;
        drawingTools.setLayout(new GridLayout(0, columns, 4, 4));
        Dimension size = drawingTools.getPreferredSize();
        int left = selection.x - bounds.x;
        int right = left + selection.width;
        int x = left - size.width - 8;
        if (x < 0) x = right + 8;
        if (x + size.width > bounds.width) x = left + 8;
        int y = selection.y - bounds.y + (selection.height - size.height) / 2;
        drawingTools.setBounds(Math.clamp(x, 0, Math.max(0, bounds.width - size.width)),
                Math.clamp(y, 0, Math.max(0, bounds.height - size.height)), size.width, size.height);
        drawingTools.revalidate();
    }

    private double scale() {
        return screens.stream().filter(screen -> screen.bounds().intersects(selection))
                .mapToDouble(screen -> Math.max(screen.configuration.getDefaultTransform().getScaleX(),
                        screen.configuration.getDefaultTransform().getScaleY()))
                .max().orElse(1);
    }

    private BufferedImage render(boolean draft) {
        double scale = scale();
        var image = new BufferedImage((int) Math.ceil(selection.width * scale),
                (int) Math.ceil(selection.height * scale), BufferedImage.TYPE_INT_ARGB);
        var graphics = image.createGraphics();
        try {
            graphics.scale(scale, scale);
            graphics.translate(-selection.x, -selection.y);
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            graphics.setStroke(new BasicStroke(3, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            graphics.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 18));
            var desktop = new Area();
            for (Screen screen : screens) {
                Rectangle bounds = screen.bounds();
                if (bounds.intersects(selection)) {
                    graphics.drawImage(screen.image, bounds.x, bounds.y, bounds.width, bounds.height, null);
                    desktop.add(new Area(bounds));
                }
            }
            graphics.clip(desktop);
            for (int index = 0; index < history; index++) {
                paintMark(graphics, image, marks.get(index), scale);
            }
            if (draft && !points.isEmpty() && tool != Tool.TEXT) {
                paintMark(graphics, image, new Mark(tool, color, points, ""), scale);
            }
            return image;
        } finally {
            graphics.dispose();
        }
    }

    private void paintMark(Graphics2D graphics, BufferedImage image, Mark mark, double scale) {
        if (mark.tool != Tool.PIXELS) {
            mark.paint(graphics);
            return;
        }
        Rectangle area = between(mark.points.getFirst(), mark.points.getLast());
        Rectangle crop = area.intersection(selection);
        if (crop.isEmpty()) return;
        int block = 12;
        int firstX = area.x + (crop.x - area.x) / block * block;
        int firstY = area.y + (crop.y - area.y) / block * block;
        for (int y = firstY; y < crop.y + crop.height; y += block) {
            for (int x = firstX; x < crop.x + crop.width; x += block) {
                Rectangle tile = new Rectangle(x, y, block, block).intersection(crop);
                int sampleX = (int) ((tile.x - selection.x + tile.width / 2.0) * scale);
                int sampleY = (int) ((tile.y - selection.y + tile.height / 2.0) * scale);
                graphics.setColor(new Color(image.getRGB(sampleX, sampleY), true));
                graphics.setComposite(AlphaComposite.Src);
                graphics.fill(tile);
            }
        }
        graphics.setComposite(AlphaComposite.SrcOver);
    }

    private void complete() {
        if (record != null) {
            if (selection.isEmpty()) return;
            var area = new Rectangle(selection);
            close();
            record.accept(area, microphoneEnabled);
            return;
        }
        output(true);
    }

    private void copy() {
        output(false);
    }

    private void output(boolean attachToChat) {
        if (selection.isEmpty()) return;
        try {
            BufferedImage image = render(false);
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new Transferable() {
                @Override public DataFlavor[] getTransferDataFlavors() {
                    return new DataFlavor[]{DataFlavor.imageFlavor};
                }

                @Override public boolean isDataFlavorSupported(DataFlavor flavor) {
                    return DataFlavor.imageFlavor.equals(flavor);
                }

                @Override public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
                    if (!isDataFlavorSupported(flavor)) throw new UnsupportedFlavorException(flavor);
                    return image;
                }
            }, null);
            if (attachToChat) attach.accept(image);
            close();
        } catch (RuntimeException failure) {
            showError("Could not finish the screenshot", failure);
        }
    }

    private void save() {
        if (selection.isEmpty()) return;
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Save Screenshot");
        chooser.setSelectedFile(new File("screenshot.png"));
        if (chooser.showSaveDialog(toolbar) != JFileChooser.APPROVE_OPTION) return;
        File file = chooser.getSelectedFile();
        if (!file.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".png")) {
            file = new File(file.getParentFile(), file.getName() + ".png");
        }
        if (file.exists() && JOptionPane.showConfirmDialog(toolbar, "Replace " + file.getName() + "?",
                "Save Screenshot", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        try {
            if (!ImageIO.write(render(false), "png", file)) throw new IOException("PNG writer unavailable");
            close();
        } catch (IOException | RuntimeException failure) {
            showError("Could not save the screenshot", failure);
        }
    }

    private void showError(String message, Exception failure) {
        JOptionPane.showMessageDialog(toolbar, message + ". " + failure.getMessage(),
                "Screenshot", JOptionPane.ERROR_MESSAGE);
    }
}
