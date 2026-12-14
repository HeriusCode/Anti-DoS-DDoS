package server.controller;

import java.awt.Desktop;
import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import javafx.animation.KeyFrame;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.beans.property.BooleanProperty;
import javafx.beans.property.DoubleProperty;
import javafx.beans.property.IntegerProperty;
import javafx.beans.property.LongProperty;
import javafx.beans.property.ObjectProperty;
import javafx.beans.property.ReadOnlyBooleanProperty;
import javafx.beans.property.ReadOnlyDoubleProperty;
import javafx.beans.property.ReadOnlyIntegerProperty;
import javafx.beans.property.ReadOnlyLongProperty;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyStringProperty;
import javafx.beans.property.SimpleBooleanProperty;
import javafx.beans.property.SimpleDoubleProperty;
import javafx.beans.property.SimpleIntegerProperty;
import javafx.beans.property.SimpleLongProperty;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.beans.property.StringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import server.config.ServerConfig;
import server.detection.AttackStatus;
import server.detection.AttackType;
import server.detection.DoSDetector;
import server.model.ClientInfo;
import server.model.ProtectionStatus;
import server.monitor.TrafficMonitor;
import server.monitor.TrafficStatistics;
import server.persistence.LabDataStore;
import server.web.RequestGuard;
import server.web.WebServer;

/** Connects the JavaFX dashboard to the real TCP/HTTP server and traffic monitor. */
public final class DashboardController implements AutoCloseable {
    private static final DateTimeFormatter CLOCK_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final int MAX_CHART_POINTS = 60;
    private static final int MAX_LOG_LINES = 250;

    private final ServerConfig config;
    private final TrafficMonitor trafficMonitor = new TrafficMonitor();
    private final DoSDetector dosDetector;
    private final RequestGuard requestGuard;
    private final WebServer webServer;
    private final LabDataStore dataStore;
    private final String authenticatedUsername;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2)).build();
    private final AtomicLong lastRequestLogNanos = new AtomicLong();
    private final AtomicLong lastProtectionLogNanos = new AtomicLong();
    private final AtomicLong connectionLimitRejections = new AtomicLong();
    private final Timeline timeline;

    private final BooleanProperty serverRunning = new SimpleBooleanProperty(false);
    private final BooleanProperty protectionEnabled = new SimpleBooleanProperty(true);
    private final BooleanProperty autoDefense = new SimpleBooleanProperty(true);
    private final BooleanProperty rateLimitActive = new SimpleBooleanProperty(true);
    private final BooleanProperty connectionLimitActive = new SimpleBooleanProperty(true);
    private final BooleanProperty blockingActive = new SimpleBooleanProperty(true);
    private final ObjectProperty<AttackStatus> attackStatus =
            new SimpleObjectProperty<>(AttackStatus.NORMAL);

    private final LongProperty totalRequests = new SimpleLongProperty();
    private final LongProperty successfulRequests = new SimpleLongProperty();
    private final LongProperty failedRequests = new SimpleLongProperty();
    private final LongProperty limitedRequests = new SimpleLongProperty();
    private final LongProperty droppedRequests = new SimpleLongProperty();
    private final LongProperty rejectedConnections = new SimpleLongProperty();
    private final IntegerProperty serverPort;
    private final IntegerProperty requestsPerSecond = new SimpleIntegerProperty();
    private final IntegerProperty activeConnections = new SimpleIntegerProperty();
    private final DoubleProperty averageResponseTime = new SimpleDoubleProperty();

    private final StringProperty clock = new SimpleStringProperty(LocalTime.now().format(CLOCK_FORMAT));
    private final StringProperty uptime = new SimpleStringProperty("00:00:00");
    private final StringProperty serverIp = new SimpleStringProperty(findPrivateIpv4());
    private final StringProperty detectionStatusText = new SimpleStringProperty("NORMAL");
    private final StringProperty detectionReason = new SimpleStringProperty("Server is stopped");
    private final StringProperty detectedAt = new SimpleStringProperty("--:--:--");

    private final ObservableList<ClientInfo> clients = FXCollections.observableArrayList();
    private final ObservableList<String> logs = FXCollections.observableArrayList();
    private final ObservableList<ChartPoint> chartPoints = FXCollections.observableArrayList();

    private Instant startedAt;
    private long chartIndex;
    private long previousChartTotal;
    private long previousChartSuccessful;
    private long previousChartLimited;
    private long previousChartDropped;
    private AttackStatus previousStatus = AttackStatus.NORMAL;
    private AttackType previousAttackType = AttackType.NONE;
    private String detectedClientIp;

    public DashboardController(ServerConfig config) {
        this(config, null, "local-user");
    }

    public DashboardController(ServerConfig config, LabDataStore dataStore,
                               String authenticatedUsername) {
        this.config = config;
        this.dataStore = dataStore;
        this.authenticatedUsername = authenticatedUsername == null || authenticatedUsername.isBlank()
                ? "local-user" : authenticatedUsername.trim();
        this.serverPort = new SimpleIntegerProperty(config.getServerPort());
        this.autoDefense.set(config.isAutoDefense());
        this.dosDetector = new DoSDetector(config);
        this.requestGuard = new RequestGuard(config);
        this.webServer = new WebServer(new ServerObserver(), requestGuard);
        appendLog("INFO", "SERVER", "APPLICATION_STARTED", "Dashboard initialized; server is stopped");
        appendLog("INFO", "SERVER", "IP_AUTO_DETECTED", "Machine 2 IPv4: " + serverIp.get());
        timeline = new Timeline(new KeyFrame(javafx.util.Duration.seconds(1), event -> updateDashboard()));
        timeline.setCycleCount(Timeline.INDEFINITE);
    }

    public void startUiUpdates() {
        timeline.play();
    }

    /** Starts the real server and opens its home page in the default browser. */
    public boolean startServer(int port) {
        return startServer(serverIp.get(), port);
    }

    /**
     * Starts the server for the selected lab IPv4 address. The selected
     * address is advertised in the UI, while the TCP listener binds to every
     * local interface so VMware Host-only clients can reach it reliably.
     */
    public boolean startServer(String ipAddress, int port) {
        if (serverRunning.get()) {
            return true;
        }
        try {
            Inet4Address bindAddress = requireLocalLabAddress(ipAddress);
            config.setServerPort(port);
            webServer.start("0.0.0.0", port);
            serverIp.set(bindAddress.getHostAddress());
            serverPort.set(port);
            startedAt = Instant.now();
            serverRunning.set(true);
            detectionReason.set("Traffic is within configured limits");
            if (dataStore != null) {
                dataStore.startSession(authenticatedUsername, bindAddress.getHostAddress(), port,
                        config, protectionSnapshot());
                dataStore.saveServerSettings("SERVER_START", authenticatedUsername,
                        config, protectionSnapshot());
            }
            appendLog("INFO", "SERVER", "SERVER_STARTED",
                    "Listening on 0.0.0.0:" + port + "; lab endpoint http://"
                            + bindAddress.getHostAddress() + ":" + port + "/");
            openServerPage();
            return true;
        } catch (IOException | IllegalArgumentException exception) {
            appendLog("ERROR", "SERVER", "START_FAILED", exception.getMessage());
            serverRunning.set(false);
            return false;
        }
    }

    private static Inet4Address requireLocalLabAddress(String input) throws IOException {
        String candidate = input == null ? "" : input.trim();
        if (candidate.isEmpty()) {
            throw new IllegalArgumentException("Server IP is required");
        }

        InetAddress resolved = InetAddress.getByName(candidate);
        if (!(resolved instanceof Inet4Address ipv4)) {
            throw new IllegalArgumentException("Only IPv4 addresses are supported in this lab version");
        }
        if (ipv4.isAnyLocalAddress() || ipv4.isMulticastAddress()
                || (!ipv4.isLoopbackAddress() && !ipv4.isSiteLocalAddress()
                && !ipv4.isLinkLocalAddress())) {
            throw new IllegalArgumentException("Use localhost or a private LAN address owned by Machine 2");
        }

        NetworkInterface network = NetworkInterface.getByInetAddress(ipv4);
        if (network == null || !network.isUp()) {
            throw new IllegalArgumentException(
                    "IP " + ipv4.getHostAddress() + " is not assigned to an active adapter on Machine 2");
        }
        return ipv4;
    }

    public void stopServer() {
        if (!serverRunning.get()) {
            return;
        }
        webServer.stop();
        serverRunning.set(false);
        startedAt = null;
        requestsPerSecond.set(0);
        activeConnections.set(0);
        attackStatus.set(AttackStatus.NORMAL);
        detectionStatusText.set("NORMAL");
        previousStatus = AttackStatus.NORMAL;
        previousAttackType = AttackType.NONE;
        detectedClientIp = null;
        detectionReason.set("Server is stopped");
        appendLog("INFO", "SERVER", "SERVER_STOPPED", "TCP listener and worker pool stopped");
        if (dataStore != null) dataStore.stopSession("USER_STOPPED");
    }

    /** Sends a background HTTP health request. It never opens a browser window. */
    public CompletableFuture<Boolean> testConnection() {
        if (!serverRunning.get()) {
            appendLog("ERROR", "SERVER", "TEST_FAILED", "Start the server before testing the connection");
            return CompletableFuture.completedFuture(false);
        }
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(getServerUrl() + "health"))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();
        return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
                .handle((response, error) -> {
                    boolean connected = error == null && response.statusCode() == 200;
                    appendLog(connected ? "INFO" : "ERROR", "SERVER",
                            connected ? "TEST_OK" : "TEST_FAILED",
                            connected ? "HTTP health check returned 200 OK"
                                    : error == null ? "HTTP status " + response.statusCode() : error.getMessage());
                    return connected;
                });
    }

    public void resetStatistics() {
        trafficMonitor.reset();
        requestGuard.reset();
        connectionLimitRejections.set(0);
        previousChartTotal = 0;
        previousChartSuccessful = 0;
        previousChartLimited = 0;
        previousChartDropped = 0;
        totalRequests.set(0);
        successfulRequests.set(0);
        failedRequests.set(0);
        limitedRequests.set(0);
        droppedRequests.set(0);
        rejectedConnections.set(0);
        requestsPerSecond.set(0);
        averageResponseTime.set(0);
        chartPoints.clear();
        clients.clear();
        attackStatus.set(AttackStatus.NORMAL);
        detectionStatusText.set("NORMAL");
        previousStatus = AttackStatus.NORMAL;
        previousAttackType = AttackType.NONE;
        detectedClientIp = null;
        detectionReason.set(serverRunning.get() ? "Statistics have been reset" : "Server is stopped");
        appendLog("INFO", "SERVER", "RESET", "Traffic statistics cleared");
    }

    public void setProtectionEnabled(boolean enabled) {
        requestGuard.setProtectionEnabled(enabled);
        protectionEnabled.set(enabled);
        setRateLimitActive(enabled);
        setConnectionLimitActive(enabled);
        setBlockingActive(enabled);
        setAutoDefense(enabled);
        appendLog(enabled ? "DEFENSE" : "WARNING", "SERVER",
                enabled ? "PROTECTION_ENABLED" : "PROTECTION_DISABLED",
                enabled ? "Protection mechanisms enabled" : "Protection mechanisms disabled");
    }

    public void setRateLimitActive(boolean enabled) {
        requestGuard.setRateLimitActive(enabled);
        updateProtectionSwitch(rateLimitActive, enabled, "RATE_LIMIT", "Rate Limiting");
    }

    public void setConnectionLimitActive(boolean enabled) {
        requestGuard.setConnectionLimitActive(enabled);
        updateProtectionSwitch(connectionLimitActive, enabled, "CONNECTION_LIMIT", "Connection Limiting");
    }

    public void setBlockingActive(boolean enabled) {
        requestGuard.setBlockingActive(enabled);
        updateProtectionSwitch(blockingActive, enabled, "TEMP_BLOCK", "Temporary Blocking");
    }

    public void setAutoDefense(boolean enabled) {
        if (autoDefense.get() == enabled) {
            return;
        }
        autoDefense.set(enabled);
        config.setAutoDefense(enabled);
        if (!enabled) requestGuard.clearBlocks();
        appendLog("INFO", "SERVER", "AUTO_DEFENSE", enabled ? "Auto Defense ON" : "Auto Defense OFF");
        if (enabled && attackStatus.get() == AttackStatus.ATTACK_DETECTED) {
            activateAutomaticDefense(detectedClientIp);
        }
    }

    /** Toggle a persistent operator block from the Client IP Monitoring table. */
    public void setClientManuallyBlocked(String ip, boolean blocked) {
        boolean changed = blocked
                ? requestGuard.blockClientManually(ip)
                : requestGuard.unblockClientManually(ip);
        if (!changed) return;

        refreshClientBlockState(ip);
        appendLog("DEFENSE", ip, blocked ? "MANUAL_BLOCK" : "MANUAL_UNBLOCK",
                blocked
                        ? "Client manually blocked until explicitly unblocked"
                        : "Manual client block removed");
    }

    private void refreshClientBlockState(String ip) {
        ClientInfo raw = trafficMonitor.clientSnapshots(config.getPerClientRateThreshold()).stream()
                .filter(client -> client.ipAddress().equals(ip))
                .findFirst()
                .orElse(null);
        for (int index = 0; index < clients.size(); index++) {
            ClientInfo current = clients.get(index);
            if (!current.ipAddress().equals(ip)) continue;
            long remaining = requestGuard.blockRemainingSeconds(ip);
            boolean blocked = remaining != 0;
            AttackStatus status = blocked ? AttackStatus.ATTACK_DETECTED
                    : raw == null ? AttackStatus.NORMAL : raw.status();
            ClientInfo source = raw == null ? current : raw;
            clients.set(index, new ClientInfo(source.ipAddress(), source.totalRequests(),
                    source.requestsPerSecond(), source.activeConnections(), status, blocked, remaining));
            break;
        }
    }

    private void updateProtectionSwitch(BooleanProperty property, boolean enabled,
                                        String event, String displayName) {
        if (property.get() == enabled) {
            return;
        }
        property.set(enabled);
        appendLog("DEFENSE", "SERVER", event, displayName + (enabled ? " ON" : " OFF"));
    }

    public void clearLogs() {
        logs.clear();
    }

    public void appendLog(String level, String ip, String event, String description) {
        if (!Platform.isFxApplicationThread()) {
            Platform.runLater(() -> appendLog(level, ip, event, description));
            return;
        }
        Instant timestamp = Instant.now();
        String safeDescription = description == null || description.isBlank() ? "No details" : description;
        String entry = "%s | %-9s | %-15s | %-20s | %s".formatted(
                LocalTime.now().format(CLOCK_FORMAT), level, ip, event, safeDescription);
        logs.add(entry);
        if (logs.size() > MAX_LOG_LINES) {
            logs.remove(0, logs.size() - MAX_LOG_LINES);
        }
        if (dataStore != null) {
            dataStore.saveSecurityEvent(timestamp, level, ip, event, safeDescription);
            if (isProtectionEvent(level, event)) {
                String clientIp = ip == null || "SERVER".equalsIgnoreCase(ip) ? null : ip;
                dataStore.saveProtectionAction(timestamp, clientIp, event,
                        protectionActionState(event, safeDescription), safeDescription);
            }
        }
    }

    private void updateDashboard() {
        clock.set(LocalTime.now().format(CLOCK_FORMAT));
        updateUptime();
        if (!serverRunning.get()) {
            return;
        }

        TrafficStatistics statistics = trafficMonitor.snapshot();
        totalRequests.set(statistics.totalRequests());
        successfulRequests.set(statistics.successfulRequests());
        failedRequests.set(statistics.failedRequests());
        limitedRequests.set(statistics.limitedRequests());
        droppedRequests.set(statistics.droppedRequests());
        rejectedConnections.set(connectionLimitRejections.get());
        activeConnections.set(statistics.activeConnections());
        averageResponseTime.set(statistics.averageResponseTimeMillis());

        int rps = (int) Math.ceil(statistics.requestsPerSecond());
        requestsPerSecond.set(rps);
        List<ClientInfo> clientSnapshots = trafficMonitor
                .clientSnapshots(config.getPerClientRateThreshold()).stream()
                .map(client -> {
                    long remaining = requestGuard.blockRemainingSeconds(client.ipAddress());
                    boolean blocked = remaining != 0;
                    return new ClientInfo(client.ipAddress(), client.totalRequests(), client.requestsPerSecond(),
                            client.activeConnections(), blocked ? AttackStatus.ATTACK_DETECTED : client.status(),
                            blocked, remaining);
                }).toList();
        clients.setAll(clientSnapshots);

        DoSDetector.Result detection = dosDetector.evaluate(statistics, clientSnapshots);
        AttackStatus next = detection.status();
        attackStatus.set(next);
        detectionStatusText.set(next == AttackStatus.ATTACK_DETECTED
                ? detection.attackType().displayName()
                : next.name().replace('_', ' '));
        detectionReason.set(detection.reason());
        detectedClientIp = detection.clientIp();
        if (next != previousStatus || detection.attackType() != previousAttackType) {
            logTransition(detection);
            previousStatus = next;
            previousAttackType = detection.attackType();
        }
        if (dataStore != null) {
            Instant snapshotTime = Instant.now();
            dataStore.saveTrafficSnapshot(snapshotTime, statistics, next, protectionSnapshot());
            dataStore.saveClientTrafficSnapshots(snapshotTime, clientSnapshots);
        }

        long totalNow = statistics.totalRequests();
        long successfulNow = statistics.successfulRequests();
        long limitedNow = statistics.limitedRequests();
        long droppedNow = statistics.droppedRequests();
        int totalDuringSecond = (int) Math.min(Integer.MAX_VALUE, Math.max(0, totalNow - previousChartTotal));
        int successfulDuringSecond = (int) Math.min(Integer.MAX_VALUE,
                Math.max(0, successfulNow - previousChartSuccessful));
        int limitedDuringSecond = (int) Math.min(Integer.MAX_VALUE, Math.max(0, limitedNow - previousChartLimited));
        int droppedDuringSecond = (int) Math.min(Integer.MAX_VALUE, Math.max(0, droppedNow - previousChartDropped));
        previousChartTotal = totalNow;
        previousChartSuccessful = successfulNow;
        previousChartLimited = limitedNow;
        previousChartDropped = droppedNow;
        chartPoints.add(new ChartPoint(++chartIndex, totalDuringSecond,
                successfulDuringSecond,
                limitedDuringSecond, droppedDuringSecond, clock.get()));
        if (chartPoints.size() > MAX_CHART_POINTS) {
            chartPoints.removeFirst();
        }
    }

    private void logTransition(DoSDetector.Result detection) {
        String source = detection.clientIp() == null ? topClientIp() : detection.clientIp();
        if (dataStore != null) {
            dataStore.saveDetectionEvent(Instant.now(), detection.clientIp(), detection.status(),
                    detection.attackType(), detection.reason(), detection.currentValue(),
                    detection.threshold());
        }
        switch (detection.status()) {
            case NORMAL -> appendLog("INFO", "SERVER", "NORMAL", "Traffic returned to normal");
            case SUSPICIOUS -> appendLog("WARNING", source, "SUSPICIOUS", detection.reason());
            case ATTACK_DETECTED -> {
                detectedAt.set(clock.get());
                String event = detection.attackType() == AttackType.DDOS
                        ? "DDOS_ATTACK" : "DOS_ATTACK";
                appendLog("ALERT", source, event, detection.reason());
                activateAutomaticDefense(detection.clientIp());
            }
        }
    }

    private void activateAutomaticDefense(String clientIp) {
        if (!autoDefense.get()) return;

        if (!protectionEnabled.get()) {
            requestGuard.setProtectionEnabled(true);
            protectionEnabled.set(true);
        }
        setRateLimitActive(true);
        setConnectionLimitActive(true);
        setBlockingActive(true);
        appendLog("DEFENSE", clientIp == null ? "SERVER" : clientIp,
                "AUTO_DEFENSE", "Rate and connection limiting activated automatically");

        if (clientIp != null && requestGuard.blockClient(clientIp)) {
            appendLog("DEFENSE", clientIp, "TEMP_BLOCK",
                    "Client blocked for " + config.getBlockDuration().toSeconds() + " seconds");
        }
    }

    private void updateUptime() {
        Duration duration = serverRunning.get() && startedAt != null
                ? Duration.between(startedAt, Instant.now()) : Duration.ZERO;
        long seconds = Math.max(0, duration.toSeconds());
        uptime.set("%02d:%02d:%02d".formatted(seconds / 3600, (seconds % 3600) / 60, seconds % 60));
    }

    private void openServerPage() {
        String url = getServerUrl();
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(URI.create(url));
                appendLog("INFO", "SERVER", "BROWSER_OPENED", "Opened " + url);
            } else {
                appendLog("WARNING", "SERVER", "BROWSER_UNAVAILABLE", "Open " + url + " manually");
            }
        } catch (IOException | RuntimeException exception) {
            appendLog("WARNING", "SERVER", "BROWSER_FAILED", exception.getMessage());
        }
    }

    private String topClientIp() {
        return clients.isEmpty() ? "UNKNOWN" : clients.getFirst().ipAddress();
    }

    /** Persists the current configuration after a user explicitly saves it. */
    public void saveSettingsSnapshot(String source) {
        if (dataStore != null) {
            dataStore.saveServerSettings(source, authenticatedUsername, config, protectionSnapshot());
        }
    }

    private static boolean isProtectionEvent(String level, String event) {
        if (event == null) return false;
        return "DEFENSE".equalsIgnoreCase(level)
                || event.contains("PROTECTION")
                || event.contains("RATE_LIMIT")
                || event.contains("CONNECTION_LIMIT")
                || event.contains("BLOCK")
                || "AUTO_DEFENSE".equals(event);
    }

    private static String protectionActionState(String event, String description) {
        String details = description == null ? "" : description.toUpperCase();
        if (event.contains("UNBLOCK")) return "RELEASED";
        if (event.contains("DISABLED") || details.endsWith(" OFF")) return "DISABLED";
        if (event.contains("ENABLED") || details.endsWith(" ON")) return "ENABLED";
        return "APPLIED";
    }

    private static String findPrivateIpv4() {
        String routedAddress = findDefaultRouteIpv4();
        if (routedAddress != null) return routedAddress;

        try {
            return NetworkInterface.networkInterfaces()
                    .filter(network -> {
                        try {
                            return network.isUp() && !network.isLoopback();
                        } catch (SocketException exception) {
                            return false;
                        }
                    })
                    .flatMap(network -> network.inetAddresses()
                            .filter(address -> address instanceof Inet4Address)
                            .map(address -> new NetworkAddress(network, (Inet4Address) address)))
                    .filter(candidate -> isUsablePrivateAddress(candidate.address()))
                    .sorted(Comparator.comparingInt(DashboardController::networkPriority)
                            .thenComparing(candidate -> candidate.address().getHostAddress()))
                    .map(candidate -> candidate.address().getHostAddress())
                    .findFirst()
                    .orElse("127.0.0.1");
        } catch (SocketException exception) {
            return "127.0.0.1";
        }
    }

    /**
     * A UDP connect does not send traffic, but lets the operating system choose
     * the interface used by its default route. This normally returns the LAN
     * Ethernet/Wi-Fi address instead of VMware, VPN or loopback adapters.
     */
    private static String findDefaultRouteIpv4() {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.connect(new InetSocketAddress("1.1.1.1", 53));
            InetAddress address = socket.getLocalAddress();
            if (address instanceof Inet4Address ipv4 && isUsablePrivateAddress(ipv4)) {
                NetworkInterface network = NetworkInterface.getByInetAddress(ipv4);
                if (network != null && network.isUp() && !network.isLoopback()) {
                    return ipv4.getHostAddress();
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Offline lab: fall back to enumerating the active interfaces below.
        }
        return null;
    }

    private static int networkPriority(NetworkAddress candidate) {
        NetworkInterface network = candidate.network();
        String description = (network.getName() + " " + network.getDisplayName())
                .toLowerCase(Locale.ROOT);
        boolean virtualName = description.contains("vmware") || description.contains("virtual")
                || description.contains("vbox") || description.contains("hyper-v")
                || description.contains("docker") || description.contains("wsl")
                || description.contains("vpn") || description.contains("tailscale")
                || description.contains("zerotier");
        if (!network.isVirtual() && !virtualName) return 0;
        return 1;
    }

    private static boolean isUsablePrivateAddress(Inet4Address ipv4) {
        if (ipv4.isAnyLocalAddress() || ipv4.isLoopbackAddress()
                || ipv4.isLinkLocalAddress() || ipv4.isMulticastAddress()) return false;
        String address = ipv4.getHostAddress();
        return address.startsWith("10.") || address.startsWith("192.168.")
                || address.matches("172\\.(1[6-9]|2\\d|3[01])\\..*");
    }

    private record NetworkAddress(NetworkInterface network, Inet4Address address) {
    }

    public ServerConfig getConfig() { return config; }
    public String getServerUrl() { return "http://" + serverIp.get() + ":" + serverPort.get() + "/"; }
    public ReadOnlyBooleanProperty serverRunningProperty() { return serverRunning; }
    public ReadOnlyBooleanProperty protectionEnabledProperty() { return protectionEnabled; }
    public ReadOnlyBooleanProperty autoDefenseProperty() { return autoDefense; }
    public ReadOnlyBooleanProperty rateLimitActiveProperty() { return rateLimitActive; }
    public ReadOnlyBooleanProperty connectionLimitActiveProperty() { return connectionLimitActive; }
    public ReadOnlyBooleanProperty blockingActiveProperty() { return blockingActive; }
    public ReadOnlyObjectProperty<AttackStatus> attackStatusProperty() { return attackStatus; }
    public ReadOnlyStringProperty detectionStatusTextProperty() { return detectionStatusText; }
    public ReadOnlyLongProperty totalRequestsProperty() { return totalRequests; }
    public ReadOnlyLongProperty successfulRequestsProperty() { return successfulRequests; }
    public ReadOnlyLongProperty failedRequestsProperty() { return failedRequests; }
    public ReadOnlyLongProperty limitedRequestsProperty() { return limitedRequests; }
    public ReadOnlyLongProperty droppedRequestsProperty() { return droppedRequests; }
    public ReadOnlyIntegerProperty serverPortProperty() { return serverPort; }
    public ReadOnlyIntegerProperty requestsPerSecondProperty() { return requestsPerSecond; }
    public ReadOnlyIntegerProperty activeConnectionsProperty() { return activeConnections; }
    public ReadOnlyLongProperty rejectedConnectionsProperty() { return rejectedConnections; }
    public ReadOnlyDoubleProperty averageResponseTimeProperty() { return averageResponseTime; }
    public ReadOnlyStringProperty clockProperty() { return clock; }
    public ReadOnlyStringProperty uptimeProperty() { return uptime; }
    public ReadOnlyStringProperty serverIpProperty() { return serverIp; }
    public ReadOnlyStringProperty detectionReasonProperty() { return detectionReason; }
    public ReadOnlyStringProperty detectedAtProperty() { return detectedAt; }
    public ObservableList<ClientInfo> getClients() { return clients; }
    public ObservableList<String> getLogs() { return logs; }
    public ObservableList<ChartPoint> getChartPoints() { return chartPoints; }

    public ProtectionStatus protectionSnapshot() {
        return new ProtectionStatus(protectionEnabled.get(), autoDefense.get(),
                rateLimitActive.get(), connectionLimitActive.get(), blockingActive.get());
    }

    @Override
    public void close() {
        timeline.stop();
        if (serverRunning.get()) stopServer();
        webServer.close();
        if (dataStore != null) dataStore.close();
    }

    private final class ServerObserver implements WebServer.Observer {
        @Override
        public void onConnectionOpened(String ip) {
            trafficMonitor.connectionOpened(ip);
        }

        @Override
        public void onConnectionClosed(String ip) {
            trafficMonitor.connectionClosed(ip);
        }

        @Override
        public void onRequestCompleted(String ip, String method, String target,
                                       int statusCode, long responseNanos) {
            trafficMonitor.requestCompleted(ip, statusCode, responseNanos);
            long now = System.nanoTime();
            long previous = lastRequestLogNanos.get();
            if (now - previous >= 1_000_000_000L && lastRequestLogNanos.compareAndSet(previous, now)) {
                appendLog(statusCode < 400 ? "INFO" : "WARNING", ip, "HTTP_REQUEST",
                        method + " " + target + " - " + statusCode + " ("
                                + Math.round(responseNanos / 1_000_000.0) + " ms)");
            }
        }

        @Override
        public void onRequestRejected(String ip, RequestGuard.Decision decision) {
            if (decision == RequestGuard.Decision.LIMITED
                    || decision == RequestGuard.Decision.GLOBAL_LIMITED) {
                trafficMonitor.requestLimited();
            }
            else trafficMonitor.requestDropped();
            if (decision == RequestGuard.Decision.CONNECTION_LIMITED) {
                connectionLimitRejections.incrementAndGet();
            }
            long now = System.nanoTime();
            long previous = lastProtectionLogNanos.get();
            if (now - previous >= 1_000_000_000L && lastProtectionLogNanos.compareAndSet(previous, now)) {
                String event = switch (decision) {
                    case LIMITED -> "RATE_LIMIT";
                    case GLOBAL_LIMITED -> "GLOBAL_RATE_LIMIT";
                    case BLOCKED -> "TEMP_BLOCK";
                    case MANUALLY_BLOCKED -> "MANUAL_BLOCK";
                    case CONNECTION_LIMITED -> "CONNECTION_LIMIT";
                    case ALLOW -> "ALLOW";
                };
                String description = switch (decision) {
                    case GLOBAL_LIMITED -> "Aggregate traffic exceeded "
                            + config.getRequestRateThreshold() + " req/sec";
                    case MANUALLY_BLOCKED -> "Rejected traffic from a manually blocked client";
                    default -> "Rejected excess lab traffic";
                };
                appendLog("DEFENSE", ip, event, description);
            }
        }

        @Override
        public void onServerError(Exception exception) {
            appendLog("ERROR", "SERVER", "SERVER_ERROR", exception.getMessage());
        }
    }

    public record ChartPoint(long index, int requestsPerSecond, int successfulRequestsPerSecond,
                             int limitedRequestsPerSecond, int droppedRequestsPerSecond,
                             String timeLabel) {
    }
}
