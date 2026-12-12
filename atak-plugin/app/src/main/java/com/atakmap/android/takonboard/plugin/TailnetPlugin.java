package com.atakmap.android.takonboard.plugin;

import android.content.Context;
import android.graphics.Color;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;

import com.atak.plugins.impl.PluginContextProvider;
import com.atak.plugins.impl.PluginLayoutInflater;
import com.atakmap.android.maps.MapView;

import gov.tak.api.plugin.IPlugin;
import gov.tak.api.plugin.IServiceController;
import gov.tak.api.ui.IHostUIService;
import gov.tak.api.ui.Pane;
import gov.tak.api.ui.PaneBuilder;
import gov.tak.api.ui.ToolbarItem;
import gov.tak.api.ui.ToolbarItemAdapter;
import gov.tak.platform.marshal.MarshalManager;

/**
 * Plugin entry point: a toolbar button that opens the login pane.
 *
 * The pane shows exactly three inputs (server, username, password) and a
 * Connect/Disconnect button. Saved credentials are used to reconnect
 * automatically whenever ATAK starts the plugin, so after the first login the
 * user never has to open the pane again.
 */
public class TailnetPlugin implements IPlugin, TailnetManager.Listener {

    private final IServiceController serviceController;
    private Context pluginContext;
    private final IHostUIService uiService;
    private final ToolbarItem toolbarItem;

    private Pane pane;
    private EditText serverField, userField, passField;
    private Button connectButton;
    private TextView statusView;
    private View stateDot;
    private CheckBox autoConnectBox;

    // Admin pages: tab row + Users page, only while the server plugin says
    // we are an admin (see onAdmin).
    private View tabs, connectPage;
    private android.widget.LinearLayout usersPage, missionsPage, devicesPage,
            channelsPage;
    private UsersTab usersTab;
    private MissionsTab missionsTab;
    private DevicesTab devicesTab;
    private ChannelsTab channelsTab;
    private AdminClient adminClient;

    private CredentialStore store;
    /** Callsign question asked (at most once per plugin session). */
    private boolean callsignChecked;
    private TailnetManager manager;
    // Last state/status, so a pane opened later still shows the current state.
    private TailnetManager.State state = TailnetManager.State.DISCONNECTED;
    private String lastStatus;

    public TailnetPlugin(IServiceController serviceController) {
        this.serviceController = serviceController;
        final PluginContextProvider ctxProvider = serviceController
                .getService(PluginContextProvider.class);
        if (ctxProvider != null) {
            pluginContext = ctxProvider.getPluginContext();
            pluginContext.setTheme(R.style.ATAKPluginTheme);
        }

        uiService = serviceController.getService(IHostUIService.class);

        // Well-known identifier so ATAK can find the button again after the
        // user rearranges the toolbar.
        toolbarItem = new ToolbarItem.Builder(
                pluginContext.getString(R.string.app_name),
                MarshalManager.marshal(
                        pluginContext.getResources().getDrawable(R.drawable.ic_launcher),
                        android.graphics.drawable.Drawable.class,
                        gov.tak.api.commons.graphics.Bitmap.class))
                .setListener(new ToolbarItemAdapter() {
                    @Override
                    public void onClick(ToolbarItem item) {
                        showPane();
                    }
                }).setIdentifier(pluginContext.getPackageName())
                .build();
    }

    @Override
    public void onStart() {
        if (uiService != null)
            uiService.addToolbarItem(toolbarItem);

        // ATAK's own context is needed for anything stored on disk (we run in
        // ATAK's process, so only ATAK's data dir is writable) and for its
        // preferences and enrollment UI.
        final Context atakContext = MapView.getMapView().getContext();
        store = new CredentialStore(atakContext);
        manager = new TailnetManager(pluginContext, atakContext, this);

        // Reconnect silently with saved credentials, if the user wants that.
        final String server = store.getServer();
        final String user = store.getUsername();
        final String pass = store.getPassword();
        if (store.isAutoConnect() && !server.isEmpty() && !user.isEmpty()
                && !pass.isEmpty())
            manager.connect(server, user, pass);
    }

    @Override
    public void onStop() {
        // dispose, not just disconnect: this instance is being unloaded
        // (ATAK exit or plugin reinstall/reload) and must stay inert.
        if (manager != null)
            manager.dispose();
        if (uiService != null)
            uiService.removeToolbarItem(toolbarItem);
    }

    /**
     * Placeholder in the empty password field: shown while a password is
     * saved for the username in the field and the password field is not
     * focused; empty otherwise.
     */
    private void updatePasswordHint() {
        final boolean saved = !store.getPassword().isEmpty()
                && userField.getText().toString().trim()
                        .equals(store.getUsername());
        passField.setHint(saved && !passField.hasFocus()
                ? pluginContext.getString(R.string.password_saved_hint)
                : null);
    }

    private void showPane() {
        if (pane == null) {
            // PluginLayoutInflater resolves our resources against the plugin
            // APK rather than ATAK's.
            final View v = PluginLayoutInflater.inflate(pluginContext,
                    R.layout.main_layout, null);
            serverField = v.findViewById(R.id.server);
            userField = v.findViewById(R.id.username);
            passField = v.findViewById(R.id.password);
            connectButton = v.findViewById(R.id.connect);
            statusView = v.findViewById(R.id.status);
            stateDot = v.findViewById(R.id.state_dot);
            autoConnectBox = v.findViewById(R.id.autoconnect);

            serverField.setText(store.getServer());
            userField.setText(store.getUsername());
            // Never pre-fill the password field; it stays stored encrypted.
            // Instead a placeholder (hint) says a password is saved: like an
            // HTML placeholder it is not a value, nothing of it is submitted,
            // and it goes away once the field is tapped.
            updatePasswordHint();
            passField.setOnFocusChangeListener(
                    (f, hasFocus) -> updatePasswordHint());
            // The saved password only applies to the saved username (see
            // onConnectClicked), so the hint follows the username field.
            userField.addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence t, int a, int b,
                        int c) {
                }

                @Override
                public void onTextChanged(CharSequence t, int a, int b,
                        int c) {
                }

                @Override
                public void afterTextChanged(Editable e) {
                    updatePasswordHint();
                }
            });
            // Show/hide the typed password. Only toggles the input type; the
            // saved password is never put into the field.
            final CheckBox showPass = v.findViewById(R.id.show_password);
            showPass.setOnCheckedChangeListener((b, checked) -> {
                passField.setInputType(InputType.TYPE_CLASS_TEXT | (checked
                        ? InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        : InputType.TYPE_TEXT_VARIATION_PASSWORD));
                passField.setSelection(passField.getText().length());
            });

            autoConnectBox.setChecked(store.isAutoConnect());
            // Takes effect immediately; no need to press Connect.
            autoConnectBox.setOnCheckedChangeListener(
                    (b, checked) -> store.setAutoConnect(checked));

            connectButton.setOnClickListener(b -> onConnectClicked());

            tabs = v.findViewById(R.id.tabs);
            connectPage = v.findViewById(R.id.connect_page);
            usersPage = v.findViewById(R.id.users_page);
            usersTab = new UsersTab(usersPage);
            missionsPage = v.findViewById(R.id.missions_page);
            missionsTab = new MissionsTab(missionsPage);
            v.findViewById(R.id.tab_connect).setOnClickListener(
                    b -> showPage(connectPage));
            v.findViewById(R.id.tab_users).setOnClickListener(
                    b -> showPage(usersPage));
            v.findViewById(R.id.tab_missions).setOnClickListener(
                    b -> showPage(missionsPage));
            devicesPage = v.findViewById(R.id.devices_page);
            devicesTab = new DevicesTab(devicesPage);
            v.findViewById(R.id.tab_devices).setOnClickListener(
                    b -> showPage(devicesPage));
            channelsPage = v.findViewById(R.id.channels_page);
            channelsTab = new ChannelsTab(channelsPage);
            v.findViewById(R.id.tab_channels).setOnClickListener(
                    b -> showPage(channelsPage));
            onAdmin(adminClient); // state known before the pane existed

            pane = new PaneBuilder(v)
                    .setMetaValue(Pane.RELATIVE_LOCATION, Pane.Location.Default)
                    .setMetaValue(Pane.PREFERRED_WIDTH_RATIO, 0.5D)
                    // Portrait: ATAK docks panes at the bottom and does not
                    // resize them for the keyboard, so a half-height pane ends
                    // up under it. 90% height keeps the inputs near the top,
                    // above the keyboard. (Landscape uses the width ratio.)
                    .setMetaValue(Pane.PREFERRED_HEIGHT_RATIO, 0.9D)
                    .build();
        }
        refreshUi();
        if (!uiService.isPaneVisible(pane))
            uiService.showPane(pane, null);
    }

    private void onConnectClicked() {
        // Close the soft keyboard: it covers the status line otherwise.
        final InputMethodManager imm = (InputMethodManager) pluginContext
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null)
            imm.hideSoftInputFromWindow(connectButton.getWindowToken(), 0);

        if (manager.isRunning() && state != TailnetManager.State.CONNECTING) {
            manager.disconnect();
            return;
        }
        final String server = serverField.getText().toString().trim();
        final String user = userField.getText().toString().trim();
        String pass = passField.getText().toString();
        // Empty password field + same user as saved = reuse saved password.
        if (pass.isEmpty() && user.equals(store.getUsername()))
            pass = store.getPassword();

        if (server.isEmpty() || user.isEmpty() || pass.isEmpty()) {
            onStatus(TailnetManager.State.ERROR, pluginContext.getString(R.string.error_fields));
            return;
        }
        try {
            store.save(server, user, pass);
        } catch (Exception e) {
            onStatus(TailnetManager.State.ERROR, "Could not store credentials: " + e.getMessage());
            return;
        }
        passField.setText("");
        updatePasswordHint(); // now saved: show the placeholder
        manager.connect(server, user, pass);
    }

    /** Called on the main thread by TailnetManager. */
    @Override
    public void onWiping() {
        // Saved login gone: nobody can reconnect from this device.
        store.clear();
    }

    @Override
    public void onAdmin(AdminClient admin) {
        adminClient = admin;
        if (tabs == null)
            return; // pane not built yet; applied when it is
        usersTab.setAdmin(admin);
        missionsTab.setAdmin(admin);
        devicesTab.setAdmin(admin);
        channelsTab.setAdmin(admin);
        tabs.setVisibility(admin != null ? View.VISIBLE : View.GONE);
        if (admin == null)
            showPage(connectPage); // never leave a non-admin on an admin page
    }

    /** Show one page (Connect, Users or Missions); admin pages reload. */
    private void showPage(View page) {
        connectPage.setVisibility(page == connectPage ? View.VISIBLE
                : View.GONE);
        usersPage.setVisibility(page == usersPage ? View.VISIBLE : View.GONE);
        missionsPage.setVisibility(page == missionsPage ? View.VISIBLE
                : View.GONE);
        devicesPage.setVisibility(page == devicesPage ? View.VISIBLE
                : View.GONE);
        channelsPage.setVisibility(page == channelsPage ? View.VISIBLE
                : View.GONE);
        if (page == usersPage)
            usersTab.onShown();
        else if (page == missionsPage)
            missionsTab.onShown();
        else if (page == devicesPage)
            devicesTab.onShown();
        else if (page == channelsPage)
            channelsTab.onShown();
    }

    /** Called on the main thread by TailnetManager. */
    @Override
    public void onStatus(TailnetManager.State state, String status) {
        // First connect of this plugin session: offer to replace ATAK's
        // generated callsign (asks; never changes it unasked).
        if (state == TailnetManager.State.CONNECTED && !callsignChecked) {
            callsignChecked = true;
            CallsignCheck.maybeAsk(store.getUsername());
        }
        this.state = state;
        this.lastStatus = status;
        refreshUi();
    }

    private void refreshUi() {
        if (statusView == null)
            return; // pane never opened
        if (lastStatus != null)
            statusView.setText(lastStatus);

        // Indicator color per state (tinting the oval drawable).
        final int color;
        switch (state) {
            case CONNECTED:
                color = Color.parseColor("#2e7d32"); // green
                break;
            case CONNECTING:
                color = Color.parseColor("#f9a825"); // amber
                break;
            case ERROR:
                color = Color.parseColor("#c62828"); // red
                break;
            default:
                color = Color.parseColor("#888888"); // grey
        }
        stateDot.getBackground().mutate().setTint(color);

        // While a connect is in progress the button is disabled; afterwards
        // it toggles between Connect and Disconnect.
        final boolean busy = state == TailnetManager.State.CONNECTING;
        connectButton.setEnabled(!busy);
        connectButton.setText(manager != null && manager.isRunning() && !busy
                ? R.string.disconnect
                : R.string.connect);
    }
}
