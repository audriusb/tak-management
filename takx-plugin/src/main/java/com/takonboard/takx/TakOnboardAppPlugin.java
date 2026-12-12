package com.takonboard.takx;

import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.takserver.ITakServerConnectionManager;
import gov.takx.api.annotation.NodeUUID;
import gov.takx.api.layer.ILayerService;
import gov.takx.api.annotation.InvokeOnEDT;
import gov.takx.api.notification.INotificationService;
import gov.takx.api.plugin.annotations.AppPlugin;
import gov.takx.api.plugin.annotations.LibraryDependency;
import gov.takx.api.plugin.annotations.PluginDescriptor;
import gov.takx.api.plugin.annotations.PluginSpecification;
import gov.takx.api.plugin.app.AAppPlugin;
import gov.takx.api.plugin.app.IAppPluginManager;
import gov.takx.api.plugin.support.SupportedPlatformVersion;
import gov.takx.api.ui.ComponentPosition;
import gov.takx.api.ui.IUISpaceManager;
import gov.takx.platform.ui.ComponentDescriptorBuilder;

import jakarta.inject.Inject;

import java.io.File;
import java.util.UUID;

import javax.swing.JTabbedPane;
import javax.swing.SwingUtilities;

/**
 * TAK Onboard for TAKX: one login joins the tailnet (embedded tunnel, same
 * Go code as the ATAK plugin) and sets up the TAK Server connection through
 * it. Starts with TAKX; reconnects automatically if it was connected.
 */
@AppPlugin(
        spec = @PluginSpecification(
                family = "com.takonboard",
                type = "takonboard",
                version = TakOnboardAppPlugin.VERSION,
                iconPath = "takonboard.png",
                minimumSupportedVersion = SupportedPlatformVersion.V5_8),
        descriptor = @PluginDescriptor(
                name = "TAK Onboard",
                description = "One login: tailnet + TAK Server connection",
                longDescription = "Joins the team's tailnet with your"
                        + " username and password and connects TAKX to the"
                        + " TAK Server through it."),
        autoStartMode = IAppPluginManager.AutoStartMode.start)
@LibraryDependency("org.json")
public class TakOnboardAppPlugin extends AAppPlugin {

    static final String VERSION = "0.1.0";

    private final ITakServerConnectionManager servers;
    private final IUISpaceManager ui;
    private final INotificationService notifications;
    private final ICommonCommoManager commo;
    private final ILayerService layers;
    /** This TAKX install's device uid (its CoT uid on the TAK Server). */
    private final UUID nodeUuid;

    private JTabbedPane tabs;
    private ConnectPanel connectPanel;
    private Connector connector;
    private File dataDir;
    private final gov.takx.api.media.IMediaManager media;
    private VideoRouter video;
    private Settings settings;
    private TakxWipe wipe;
    /** Callsign question asked once per TAKX run at most. */
    private volatile boolean callsignChecked;
    /**
     * Left by an earlier version after a remote wipe (locked the plugin for
     * good). No longer used: like on Android, the plugin is simply fresh
     * after a wipe and can be set up again. Removed if found.
     */
    private static final String WIPED_MARKER = "WIPED";
    /** Optional services (wipe only); missing ones are skipped. */
    private final jakarta.enterprise.inject.Instance<
            gov.takx.api.mapobject.IMapObjectManager> mapObjects;
    private final jakarta.enterprise.inject.Instance<
            gov.tak.api.comms.takserver.IDataPackageManager> packages;
    /** Admin tabs, shown only while connected as an admin. */
    private final AdminPanel[] adminPanels = { new UsersPanel(),
            new MissionsPanel(), new DevicesPanel(), new ChannelsPanel() };
    private static final String[] ADMIN_TITLES = { "Users", "Missions",
            "Devices", "Channels" };

    @Inject
    public TakOnboardAppPlugin(ITakServerConnectionManager servers,
            IUISpaceManager ui, INotificationService notifications,
            ICommonCommoManager commo, ILayerService layers,
            gov.takx.api.media.IMediaManager media,
            jakarta.enterprise.inject.Instance<
                    gov.takx.api.mapobject.IMapObjectManager> mapObjects,
            jakarta.enterprise.inject.Instance<
                    gov.tak.api.comms.takserver.IDataPackageManager> packages,
            @NodeUUID UUID nodeUuid) {
        this.media = media;
        this.mapObjects = mapObjects;
        this.packages = packages;
        this.servers = servers;
        this.ui = ui;
        this.notifications = notifications;
        this.commo = commo;
        this.layers = layers;
        this.nodeUuid = nodeUuid;
    }

    @Override
    public void start() {
        dataDir = new File(delegate.getProgramDataDirectory(),
                "TAKOnboard");
        dataDir.mkdirs();
        new File(dataDir, WIPED_MARKER).delete();
        initSession();
        setupUi(settings);
        // Was connected when TAKX last closed: reconnect (tunnel node key
        // and the enrolled certificate; no password needed).
        if (settings.autoConnect() && !settings.server().isEmpty())
            connector.connect(settings.server(), settings.username(), null);
    }

    /**
     * Settings, connector, video router and wipe handling, from what is on
     * disk (fresh after a wipe). Used at start and by "Set up again".
     */
    private void initSession() {
        settings = new Settings(dataDir);
        connector = new Connector(dataDir, settings, servers,
                (s, text) -> {
                    if (connectPanel != null)
                        connectPanel.onStatus(s, text);
                });
        connector.setOnTak(this::onTak);
        video = new VideoRouter(dataDir, media, commo);
        video.restoreLeftovers(); // after a crash while connected
        connector.video = video;
        wipe = new TakxWipe(commo, nodeUuid.toString(), new TakxWipe.Steps() {
            @Override
            public void wipeOnboard() {
                wipeOnboardData();
            }

            @Override
            public void wipeTakxData() {
                TakOnboardAppPlugin.this.wipeTakxData();
            }

            @Override
            public void lock() {
                SwingUtilities.invokeLater(
                        TakOnboardAppPlugin.this::lockUi);
            }
        });
    }

    @InvokeOnEDT
    private void setupUi(Settings settings) {
        connectPanel = new ConnectPanel(settings, connector);
        tabs = new JTabbedPane();
        tabs.addTab("Connect", connectPanel);
        // Selecting an admin tab (re)loads it.
        tabs.addChangeListener(e -> {
            final java.awt.Component c = tabs.getSelectedComponent();
            if (c instanceof AdminPanel)
                ((AdminPanel) c).onShown();
        });
        ui.addComponent(new ComponentDescriptorBuilder(tabs, "TAK Onboard")
                .setIcon(TakOnboardAppPlugin.class
                        .getResource("/takonboard.png"))
                .setTooltipText("TAK Onboard")
                .setComponentPosition(ComponentPosition.RIGHT)
                .build(), tabs);
    }

    /**
     * TAK connection up (true) or gone (false). Worker thread. On up:
     * map sources from our device profile, then ask the server plugin
     * whether we are an admin (admin tabs).
     */
    private void onTak(boolean up) {
        if (!up) {
            wipe.detach();
            SwingUtilities.invokeLater(() -> showAdmin(null));
            return;
        }
        final javax.net.ssl.SSLContext ssl;
        try {
            ssl = connector.sslContext();
        } catch (Exception e) {
            Log.w("TakOnboard", "no TLS context for REST calls: " + e);
            return;
        }
        MapProfile.fetchAndApply(connector.server, connector.apiPort, ssl,
                nodeUuid.toString(), layers, dataDir);
        final AdminClient admin = new AdminClient(commo, connector.server,
                connector.apiPort, () -> ssl);
        // First of all: is this install to be wiped?
        wipe.attach(admin);
        if (!callsignChecked) {
            callsignChecked = true;
            SwingUtilities.invokeLater(() -> CallsignCheck.maybeAsk(tabs,
                    settings, settings.username()));
        }
        // Right after a TAK Server restart its API cannot reach plugins for
        // a while, and the very first request can come before TAK knows
        // our stream: retry a few times.
        for (int attempt = 1; attempt <= 3 && connector.isRunning();
                attempt++) {
            try {
                final org.json.JSONObject who = admin.request("whoami", null);
                Log.i("TakOnboard", "whoami: " + who);
                if (who.optBoolean("admin", false))
                    SwingUtilities.invokeLater(() -> showAdmin(admin));
                return;
            } catch (Exception e) {
                Log.w("TakOnboard", "whoami attempt " + attempt + " failed: "
                        + e);
                try {
                    Thread.sleep(attempt == 1 ? 3_000 : 10_000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }

    // ------------------------------------------------------------------ wipe

    /** Wipe step 2: login, tunnel, TAK entry, certificates, plugin data. */
    private void wipeOnboardData() {
        try {
            connector.wipeOnboard();
        } catch (Exception e) {
            Log.e("TakOnboard", "wipe: connector", e);
        }
        // Plugin data: settings, tunnel state (node key), video routes.
        // The native library stays: it is loaded and holds nothing secret.
        final File[] files = dataDir.listFiles();
        if (files != null)
            for (File f : files)
                if (!f.getName().equals("native"))
                    deleteTree(f);
    }

    /**
     * Wipe step 3: TAKX's own data. Map objects, media and data packages
     * through TAKX (so its database forgets them), then the files behind
     * them: project attachments, media, data packages, overlays, shape
     * files, contacts, mission sync data, server group lists. Maps,
     * imagery, layers and map caches stay.
     */
    private void wipeTakxData() {
        try {
            SwingUtilities.invokeAndWait(() -> {
                if (mapObjects.isResolvable()) {
                    int n = 0;
                    for (gov.takx.api.mapobject.IMapObject o
                            : new java.util.ArrayList<>(
                                    mapObjects.get().getMapObjects()))
                        try {
                            mapObjects.get().deleteMapObject(o);
                            n++;
                        } catch (Exception e) {
                            Log.d("TakOnboard", "wipe: map object: " + e);
                        }
                    Log.w("TakOnboard", "wipe: " + n + " map objects deleted");
                }
                for (gov.takx.api.media.IMedia m
                        : new java.util.ArrayList<>(media.getAllMedia()))
                    try {
                        media.removeMedia(m);
                    } catch (Exception e) {
                        Log.d("TakOnboard", "wipe: media: " + e);
                    }
            });
        } catch (Exception e) {
            Log.e("TakOnboard", "wipe: TAKX objects", e);
        }
        if (packages.isResolvable())
            try {
                deleteContents(packages.get().getRootDir());
            } catch (Exception e) {
                Log.w("TakOnboard", "wipe: data packages: " + e);
            }
        final File projectData = new File(dataDir.getParentFile(),
                "ProjectData");
        deleteContents(new File(projectData, "Globals/Files/DataSync"));
        deleteContents(new File(projectData, "Globals/Files/Groups"));
        final File[] projects = new File(projectData, "Projects").listFiles();
        if (projects != null)
            for (File p : projects)
                for (String sub : new String[] { "Attachments", "Contacts",
                        "DataPackages", "MediaManager", "overlays",
                        "ShapeFiles" })
                    deleteContents(new File(p, "Files/" + sub));
        Log.w("TakOnboard", "wipe: TAKX data deleted (maps kept)");
    }

    /**
     * Wipe step 4: the plugin shows the wiped notice instead of its tabs,
     * with "Set up again" for a fresh login. Swing thread.
     */
    private void lockUi() {
        if (tabs == null)
            return;
        tabs.removeAll();
        tabs.addTab("TAK Onboard", wipedNotice(this::setUpAgain));
    }

    /** "Set up again" after a wipe: fresh session, empty Connect tab. */
    private void setUpAgain() {
        final Connector old = connector;
        new Thread(() -> {
            if (old != null)
                old.dispose();
            initSession(); // the wipe deleted the old settings: all fresh
            SwingUtilities.invokeLater(() -> {
                connectPanel = new ConnectPanel(settings, connector);
                tabs.removeAll();
                tabs.addTab("Connect", connectPanel);
            });
        }, "takonboard-setup").start();
    }

    private static javax.swing.JComponent wipedNotice(Runnable setUpAgain) {
        final javax.swing.JLabel l = new javax.swing.JLabel("<html><b>This"
                + " install was wiped.</b><br><br>An administrator marked it"
                + " as compromised. The TAK Onboard login, the server"
                + " connection and the TAK data on this computer were"
                + " removed; maps were kept.<br><br>To use it again, an"
                + " administrator has to enable your account first.</html>");
        l.setVerticalAlignment(javax.swing.SwingConstants.TOP);
        final javax.swing.JButton again = new javax.swing.JButton(
                "Set up again");
        again.addActionListener(e -> setUpAgain.run());
        final javax.swing.JPanel p = new javax.swing.JPanel(
                new java.awt.BorderLayout(0, 12));
        p.setBorder(javax.swing.BorderFactory.createEmptyBorder(12, 12, 12,
                12));
        p.add(l, java.awt.BorderLayout.CENTER);
        p.add(again, java.awt.BorderLayout.SOUTH);
        final javax.swing.JPanel top = new javax.swing.JPanel(
                new java.awt.BorderLayout());
        top.add(p, java.awt.BorderLayout.NORTH);
        return top;
    }

    private static void deleteContents(File dir) {
        final File[] files = dir == null ? null : dir.listFiles();
        if (files != null)
            for (File f : files)
                deleteTree(f);
    }

    private static void deleteTree(File f) {
        if (f.isDirectory() && !java.nio.file.Files.isSymbolicLink(f.toPath()))
            deleteContents(f);
        if (!f.delete() && f.exists())
            Log.w("TakOnboard", "wipe: could not delete " + f);
    }

    /** Add (admin != null) or remove the admin tabs. Swing thread. */
    private void showAdmin(AdminClient admin) {
        if (tabs == null)
            return;
        for (int i = 0; i < adminPanels.length; i++) {
            final AdminPanel p = adminPanels[i];
            p.setAdmin(admin);
            final int at = tabs.indexOfComponent(p);
            if (admin != null && at < 0)
                tabs.addTab(ADMIN_TITLES[i], p);
            else if (admin == null && at >= 0)
                tabs.removeTabAt(at);
        }
    }

    @Override
    public void stop() {
        if (connector != null)
            connector.dispose();
        teardownUi();
    }

    @InvokeOnEDT
    private void teardownUi() {
        if (tabs != null)
            ui.removeComponent(tabs);
        tabs = null;
    }

    @Override
    public void shutdown() {
        stop();
    }
}
