package com.edgeguard.ui;

import com.edgeguard.config.RmiConfig;
import com.edgeguard.model.ClassificationEvent;
import com.edgeguard.model.VibrationClass;
import com.edgeguard.model.VibrationReading;
import com.edgeguard.rmi.CollisionAlertService;
import com.edgeguard.rmi.DashboardSnapshot;
import com.edgeguard.ui.DashboardFormatter.DashboardData;

import javax.swing.BorderFactory;
import javax.swing.JButton;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSplitPane;
import javax.swing.JTable;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.rmi.NotBoundException;
import java.rmi.RemoteException;
import java.rmi.registry.LocateRegistry;
import java.rmi.registry.Registry;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Java Swing live telemetry dashboard for EdgeGuard.
 * Connects to {@link CollisionAlertService} over Java RMI and performs all remote
 * calls off the Event Dispatch Thread using {@link SwingWorker}.
 */
public final class EdgeGuardDashboard extends JFrame {

    private static final Logger LOGGER = Logger.getLogger(EdgeGuardDashboard.class.getName());
    private static final int RECENT_LIMIT = 30;
    private static final int TOP_EVENTS_LIMIT = 20;
    private static final DateTimeFormatter FOOTER_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    private final RmiConfig rmiConfig;
    private final int refreshIntervalMs;
    private final AtomicBoolean refreshInFlight = new AtomicBoolean(false);

    private volatile CollisionAlertService remoteService;
    private final Timer refreshTimer;

    private final JLabel connectionBadge = new JLabel("CONNECTING...", SwingConstants.CENTER);
    private final JLabel statusBadge = new JLabel("WAITING FOR DATA", SwingConstants.CENTER);
    private final JLabel severityValueLabel = new JLabel("—", SwingConstants.CENTER);
    private final JLabel liveCountsLabel = new JLabel("BASELINE: 0   |   NORMAL: 0   |   ABNORMAL: 0", SwingConstants.CENTER);
    private final JLabel persistedCountsLabel = new JLabel("BASELINE: 0   |   NORMAL: 0   |   ABNORMAL: 0", SwingConstants.CENTER);
    private final JLabel footerStatusLabel = new JLabel("Waiting for first RMI poll...");

    private final DefaultTableModel readingsTableModel;
    private final DefaultTableModel topEventsTableModel;

    public EdgeGuardDashboard(RmiConfig rmiConfig, int refreshIntervalMs) {
        super("EdgeGuard — Live Vibration & Collision Alert Dashboard");
        this.rmiConfig = Objects.requireNonNull(rmiConfig, "rmiConfig must not be null");
        if (refreshIntervalMs < DashboardFormatter.MIN_REFRESH_MS) {
            throw new IllegalArgumentException(
                    "refreshIntervalMs must be >= " + DashboardFormatter.MIN_REFRESH_MS);
        }
        this.refreshIntervalMs = refreshIntervalMs;

        this.readingsTableModel = createReadOnlyModel(
                new String[]{"Time (ms)", "Acc Std (g)", "Gyro Std (deg/s)", "Received At"});
        this.topEventsTableModel = createReadOnlyModel(
                new String[]{"Time (ms)", "Class", "Severity Score", "Received At"});

        initUi();

        this.refreshTimer = new Timer(refreshIntervalMs, e -> triggerRefresh());
        this.refreshTimer.setInitialDelay(0);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                refreshTimer.stop();
            }
        });
    }

    private void initUi() {
        setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        setMinimumSize(new Dimension(1020, 660));
        setLayout(new BorderLayout(12, 12));
        ((JPanel) getContentPane()).setBorder(BorderFactory.createEmptyBorder(12, 14, 10, 14));

        add(buildHeaderPanel(), BorderLayout.NORTH);
        add(buildCenterPanel(), BorderLayout.CENTER);
        add(buildFooterPanel(), BorderLayout.SOUTH);

        pack();
        setLocationRelativeTo(null);
    }

    private JPanel buildHeaderPanel() {
        JPanel header = new JPanel(new BorderLayout(12, 8));
        header.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(203, 213, 225)),
                BorderFactory.createEmptyBorder(0, 0, 10, 0)));

        JPanel titles = new JPanel(new GridLayout(2, 1, 0, 2));
        JLabel titleLabel = new JLabel("EdgeGuard Vibration Monitor");
        titleLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 20));
        JLabel endpointLabel = new JLabel(
                "RMI Target: " + rmiConfig.host() + ":" + rmiConfig.port() + "/" + rmiConfig.serviceName());
        endpointLabel.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        endpointLabel.setForeground(new Color(71, 85, 105));
        titles.add(titleLabel);
        titles.add(endpointLabel);

        JPanel rightControls = new JPanel(new BorderLayout(8, 0));
        connectionBadge.setOpaque(true);
        connectionBadge.setForeground(Color.WHITE);
        connectionBadge.setBackground(DashboardFormatter.COLOR_DISCONNECTED);
        connectionBadge.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        connectionBadge.setBorder(BorderFactory.createEmptyBorder(6, 12, 6, 12));

        JButton refreshButton = new JButton("Refresh Now");
        refreshButton.addActionListener(e -> triggerRefresh());

        rightControls.add(connectionBadge, BorderLayout.CENTER);
        rightControls.add(refreshButton, BorderLayout.EAST);

        header.add(titles, BorderLayout.WEST);
        header.add(rightControls, BorderLayout.EAST);
        return header;
    }

    private JPanel buildCenterPanel() {
        JPanel center = new JPanel(new BorderLayout(12, 12));

        JPanel kpiGrid = new JPanel(new GridLayout(1, 4, 10, 0));
        statusBadge.setOpaque(true);
        statusBadge.setForeground(Color.WHITE);
        statusBadge.setBackground(DashboardFormatter.COLOR_WAITING);
        statusBadge.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 20));
        statusBadge.setBorder(BorderFactory.createEmptyBorder(12, 8, 12, 8));

        severityValueLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 26));
        severityValueLabel.setForeground(new Color(15, 23, 42));

        liveCountsLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));
        persistedCountsLabel.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 12));

        kpiGrid.add(wrapCard("Live Classification", statusBadge));
        kpiGrid.add(wrapCard("Latest Severity Score", severityValueLabel));
        kpiGrid.add(wrapCard("Live Window Counts", liveCountsLabel));
        kpiGrid.add(wrapCard("Persisted SQLite Counts", persistedCountsLabel));

        JTable readingsTable = createStyledTable(readingsTableModel, false);
        JTable topEventsTable = createStyledTable(topEventsTableModel, true);

        JPanel leftPane = wrapCard("Recent Sensor Readings (32-Sample Windows)", new JScrollPane(readingsTable));
        JPanel rightPane = wrapCard("Historical Top-Severity Events (SQLite)", new JScrollPane(topEventsTable));

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftPane, rightPane);
        splitPane.setResizeWeight(0.5);
        splitPane.setDividerLocation(490);

        center.add(kpiGrid, BorderLayout.NORTH);
        center.add(splitPane, BorderLayout.CENTER);
        return center;
    }

    private JPanel buildFooterPanel() {
        JPanel footer = new JPanel(new BorderLayout());
        footerStatusLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        footerStatusLabel.setForeground(new Color(71, 85, 105));
        JLabel intervalLabel = new JLabel("Refresh: " + refreshIntervalMs + " ms");
        intervalLabel.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 12));
        intervalLabel.setForeground(new Color(71, 85, 105));

        footer.add(footerStatusLabel, BorderLayout.WEST);
        footer.add(intervalLabel, BorderLayout.EAST);
        return footer;
    }

    private static JPanel wrapCard(String title, Component content) {
        JPanel card = new JPanel(new BorderLayout(6, 6));
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createTitledBorder(
                        BorderFactory.createLineBorder(new Color(203, 213, 225)),
                        title),
                BorderFactory.createEmptyBorder(6, 8, 6, 8)));
        card.add(content, BorderLayout.CENTER);
        return card;
    }

    private static DefaultTableModel createReadOnlyModel(String[] columns) {
        return new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
    }

    private static JTable createStyledTable(DefaultTableModel model, boolean highlightAbnormal) {
        JTable table = new JTable(model);
        table.setRowHeight(24);
        table.setFillsViewportHeight(true);
        table.getTableHeader().setReorderingAllowed(false);

        if (highlightAbnormal) {
            table.setDefaultRenderer(Object.class, new DefaultTableCellRenderer() {
                @Override
                public Component getTableCellRendererComponent(
                        JTable tbl, Object value, boolean isSelected, boolean hasFocus, int row, int column) {
                    Component comp = super.getTableCellRendererComponent(
                            tbl, value, isSelected, hasFocus, row, column);
                    if (!isSelected) {
                        Object clsVal = tbl.getValueAt(row, 1);
                        if ("ABNORMAL".equals(clsVal)) {
                            comp.setBackground(new Color(254, 226, 226));
                            comp.setForeground(new Color(153, 27, 27));
                        } else if ("NORMAL".equals(clsVal)) {
                            comp.setBackground(new Color(240, 253, 244));
                            comp.setForeground(new Color(22, 101, 52));
                        } else {
                            comp.setBackground(Color.WHITE);
                            comp.setForeground(Color.BLACK);
                        }
                    }
                    return comp;
                }
            });
        }
        return table;
    }

    public void startPolling() {
        refreshTimer.start();
    }

    private void triggerRefresh() {
        if (!refreshInFlight.compareAndSet(false, true)) {
            return;
        }

        new SwingWorker<DashboardData, Void>() {
            @Override
            protected DashboardData doInBackground() throws Exception {
                try {
                    return fetchDashboardData();
                } catch (RemoteException | NotBoundException firstFailure) {
                    remoteService = null;
                    return fetchDashboardData();
                }
            }

            @Override
            protected void done() {
                try {
                    DashboardData data = get();
                    applyData(data);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    applyDisconnected(cause);
                } finally {
                    refreshInFlight.set(false);
                }
            }
        }.execute();
    }

    private DashboardData fetchDashboardData() throws RemoteException, NotBoundException {
        CollisionAlertService service = this.remoteService;
        if (service == null) {
            Registry registry = LocateRegistry.getRegistry(rmiConfig.host(), rmiConfig.port());
            service = (CollisionAlertService) registry.lookup(rmiConfig.serviceName());
            this.remoteService = service;
        }

        DashboardSnapshot snapshot = service.getLiveSnapshot(RECENT_LIMIT, TOP_EVENTS_LIMIT);
        List<ClassificationEvent> historicalTop = service.getHistoricalTopSeverityEvents(TOP_EVENTS_LIMIT);
        Map<VibrationClass, Long> persistedCounts = service.getPersistedClassificationCounts();
        return new DashboardData(snapshot, historicalTop, persistedCounts);
    }

    private void applyData(DashboardData data) {
        connectionBadge.setText("CONNECTED");
        connectionBadge.setBackground(DashboardFormatter.COLOR_NORMAL);

        DashboardSnapshot snapshot = data.liveSnapshot();
        ClassificationEvent latest = snapshot.latestEvent();

        statusBadge.setText(DashboardFormatter.formatStatusLabel(latest));
        statusBadge.setBackground(DashboardFormatter.statusColor(latest));
        severityValueLabel.setText(DashboardFormatter.formatSeverityScore(latest));

        liveCountsLabel.setText(DashboardFormatter.formatCountsSummary(snapshot.classificationCounts()));
        persistedCountsLabel.setText(DashboardFormatter.formatCountsSummary(data.persistedCounts()));

        readingsTableModel.setRowCount(0);
        List<VibrationReading> recent = snapshot.recentReadings();
        for (int i = recent.size() - 1; i >= 0; i--) {
            readingsTableModel.addRow(DashboardFormatter.toReadingRow(recent.get(i)));
        }

        topEventsTableModel.setRowCount(0);
        for (ClassificationEvent event : data.historicalTopEvents()) {
            topEventsTableModel.addRow(DashboardFormatter.toEventRow(event));
        }

        footerStatusLabel.setText("Last updated: " + FOOTER_TIME.format(Instant.now()));
    }

    private void applyDisconnected(Throwable cause) {
        remoteService = null;
        connectionBadge.setText("DISCONNECTED");
        connectionBadge.setBackground(DashboardFormatter.COLOR_DISCONNECTED);
        footerStatusLabel.setText("RMI disconnected (" + cause.getClass().getSimpleName()
                + ": " + cause.getMessage() + ") — retrying automatically...");
        LOGGER.log(Level.FINE, "Dashboard RMI poll failed", cause);
    }

    public static void main(String[] args) {
        final RmiConfig rmiConfig;
        final int refreshMs;
        try {
            rmiConfig = RmiConfig.loadPermissive(args);
            refreshMs = DashboardFormatter.parseRefreshIntervalMs(args, System.getenv());
        } catch (IllegalArgumentException e) {
            System.err.println("Invalid EdgeGuardDashboard configuration: " + e.getMessage());
            System.exit(1);
            return;
        }

        SwingUtilities.invokeLater(() -> {
            try {
                for (UIManager.LookAndFeelInfo info : UIManager.getInstalledLookAndFeels()) {
                    if ("Nimbus".equals(info.getName())) {
                        UIManager.setLookAndFeel(info.getClassName());
                        break;
                    }
                }
            } catch (Exception ignored) {
                // Fallback to default Swing Look & Feel.
            }

            EdgeGuardDashboard dashboard = new EdgeGuardDashboard(rmiConfig, refreshMs);
            dashboard.setVisible(true);
            dashboard.startPolling();
        });
    }
}

