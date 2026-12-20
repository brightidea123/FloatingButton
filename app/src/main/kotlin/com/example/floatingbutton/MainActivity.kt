package com.example.floatingbutton

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: View
    private lateinit var appListView: ListView
    private lateinit var searchEditText: EditText
    private lateinit var showPackageNameCheckbox: CheckBox
    private lateinit var adapter: AppListAdapter

    private var allApps: List<AppInfo> = emptyList()
    private var displayApps: MutableList<AppInfo> = mutableListOf()

    private val settingsResultLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            checkAndRequestPermissions()
        }

    private val runtimePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
            if (granted.values.all { it }) {
                continuePermissionFlow()
            } else {
                Toast.makeText(this, R.string.permissions_required, Toast.LENGTH_LONG).show()
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        routeIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The service may reuse a live activity instance; re-route on every intent.
        setIntent(intent)
        routeIntent(intent)
    }

    private fun routeIntent(intent: Intent) {
        when {
            intent.getBooleanExtra(EXTRA_MENU_MODE, false) -> showControlScreen()
            intent.getBooleanExtra(EXTRA_CHOOSE_APP_MODE, false) -> showAppChooser()
            intent.getBooleanExtra(EXTRA_KEEP_ALIVE_APPS_MODE, false) -> showKeepAliveAppSelector()
            // A bare launcher intent (no service extras) must never land on
            // the control screen: after an unlock HyperOS restores the last
            // activity from recents, which was often this menu — the user
            // then sat on a settings screen for seconds before the tracked
            // app opened. Treat it as "user reopened the app": launch the
            // primary tracked app and leave.
            !isMonitoringOn() -> checkAndRequestPermissions()
            else -> launchPrimaryAndFinish()
        }
    }

    /**
     * Launcher-style entry without the service's menu extra: hand off to the
     * primary tracked app and close immediately, so the menu is never shown
     * unless the user explicitly long-pressed the floating button.
     */
    private fun launchPrimaryAndFinish() {
        // The floating button only exists while the service runs; a bare
        // launch (icon tap, or the system restoring this activity from
        // recents after an unlock) must (re)start it — the watchdog alone
        // can take up to 15 minutes to notice it is gone.
        if (getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(FloatingButtonApp.KEY_MONITORING_ON, false)
        ) {
            runCatching {
                ContextCompat.startForegroundService(
                    this, Intent(this, FloatingService::class.java)
                )
            }
        }
        val pkg = TrackedApps.installedTracked(this).firstOrNull()?.first
        if (pkg != null) {
            runCatching {
                startActivity(
                    packageManager.getLaunchIntentForPackage(pkg)?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
        finish()
    }

    private fun isMonitoringOn(): Boolean =
        getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(FloatingButtonApp.KEY_MONITORING_ON, false)

    // ------------------------------------------------------------------
    // Long-press control menu (launched by FloatingService)
    // ------------------------------------------------------------------

    private fun showControlScreen() {
        // A plain opaque screen instead of a dialog on a transparent activity:
        // HyperOS dismisses the dialog activity before it can be used.
        setContentView(R.layout.activity_menu)
        applyWindowInsets(findViewById(R.id.menuRootLayout))

        val prefs = getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
        val alertsSwitch = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.alertsSwitch)
        val alertsStatusText = findViewById<TextView>(R.id.alertsStatusText)
        val grantAccessButton = findViewById<View>(R.id.alertsGrantAccessButton)

        alertsSwitch.isChecked = prefs.getBoolean(FloatingButtonApp.KEY_ALERTS_ENABLED, true)
        alertsSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(FloatingButtonApp.KEY_ALERTS_ENABLED, checked).apply()
        }

        // Floating button transparency: live-applied to the overlay window
        // so the user can see the effect immediately.
        val alphaSlider = findViewById<com.google.android.material.slider.Slider>(
            R.id.buttonAlphaSlider
        )
        alphaSlider.value = prefs.getFloat(FloatingButtonApp.KEY_BUTTON_ALPHA, 1f)
        alphaSlider.addOnChangeListener { _, value, _ ->
            prefs.edit().putFloat(FloatingButtonApp.KEY_BUTTON_ALPHA, value).apply()
            FloatingService.applyButtonAlpha(value)
        }

        // Keep-alive apps entry: opens the checkbox selection screen. The
        // button carries a checkmark while at least one app is tracked.
        val keepAliveButton = findViewById<com.google.android.material.button.MaterialButton>(
            R.id.menuKeepAliveAppsButton
        )
        fun refreshKeepAliveButton() {
            val anyTracked = TrackedApps.get(this).isNotEmpty()
            keepAliveButton.icon = if (anyTracked)
                androidx.core.content.ContextCompat.getDrawable(this, android.R.drawable.checkbox_on_background)
                    ?: keepAliveButton.icon
            else null
            keepAliveButton.iconGravity =
                com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START
        }
        refreshKeepAliveButton()
        keepAliveButton.setOnClickListener {
            showKeepAliveAppSelector()
        }

        // Battery whitelist shortcut for the tracked driver apps: HyperOS
        // freezes background location otherwise, which stalls Dasher's
        // navigation even while Google Maps keeps working. Opens the app's
        // system settings so the user can set Battery to "Unrestricted".
        val batteryButton = findViewById<View>(R.id.menuBatteryButton)
        val trackedInstalled = TrackedApps.installedTracked(this)
        batteryButton.visibility = if (trackedInstalled.isEmpty()) View.GONE else View.VISIBLE
        batteryButton.setOnClickListener {
            val pkg = TrackedApps.installedTracked(this).firstOrNull()?.first
            if (pkg != null && TrackedAppHealth.openBatterySettings(this, pkg)) {
                Toast.makeText(
                    this,
                    getString(R.string.battery_whitelist_hint, pkg),
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        val gloveSwitch = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.gloveSwitch)
        gloveSwitch.isChecked = prefs.getBoolean(FloatingButtonApp.KEY_GLOVE_MODE, false)
        gloveSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(FloatingButtonApp.KEY_GLOVE_MODE, checked).apply()
        }

        // Android lock-screen PIN injected after the swipe. Stored
        // encrypted in the Android Keystore (SecurePinStore). The field
        // never rewrites itself while typing (that truncated long PINs at
        // the mask point); it saves silently on every change and only
        // masks when the screen goes away.
        val pinField = findViewById<EditText>(R.id.unlockPinEditText)
        if (SecurePinStore.hasPin(this)) {
            // A PIN is already stored: show masked placeholders; tapping
            // the field clears it so a new PIN can be typed from scratch.
            pinField.setText("\u2022".repeat(6))
            pinField.setOnClickListener {
                pinField.setText("")
                pinField.isFocusable = true
                pinField.isFocusableInTouchMode = true
                pinField.requestFocus()
            }
        } else {
            pinField.hint = getString(R.string.unlock_pin_hint)
        }
        pinField.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val digits = s?.toString()?.filter { it.isDigit() }?.take(12).orEmpty()
                // Save silently as the user types; no field mutation here.
                if (digits.length >= 4) {
                    SecurePinStore.savePin(this@MainActivity, digits)
                }
            }
        })

        val volumeSwitch = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.volumeSwitch)
        volumeSwitch.isChecked = prefs.getBoolean(FloatingButtonApp.KEY_MAX_ALARM_VOLUME, true)
        volumeSwitch.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean(FloatingButtonApp.KEY_MAX_ALARM_VOLUME, checked).apply()
            if (!checked) OrderAlert.restoreAlarmVolume(this)
        }

        // Brightness-permission shortcut: hidden once granted.
        val brightnessButton = findViewById<View>(R.id.menuBrightnessButton)
        brightnessButton.visibility =
            if (Settings.System.canWrite(this)) View.GONE else View.VISIBLE
        brightnessButton.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    }
                )
            }
        }

        val listenerEnabled = isNotificationListenerEnabled()
        alertsStatusText.setText(
            if (listenerEnabled) R.string.alerts_listener_enabled
            else R.string.alerts_listener_disabled
        )
        grantAccessButton.visibility = if (listenerEnabled) View.GONE else View.VISIBLE
        grantAccessButton.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        findViewById<View>(R.id.menuChangeAppButton).setOnClickListener {
            showAppChooser()
        }
        findViewById<View>(R.id.menuTestAlertButton).setOnClickListener {
            OrderAlert.trigger(
                this,
                getString(R.string.alert_title_fallback),
                getString(R.string.alert_test_body)
            )
        }
        findViewById<View>(R.id.menuTestLockButton).setOnClickListener {
            startActivity(
                Intent(this, LockScreenActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        findViewById<View>(R.id.menuPatternButton).setOnClickListener {
            startActivity(Intent(this, PatternSetupActivity::class.java))
        }
        findViewById<View>(R.id.menuExitButton).setOnClickListener {
            FloatingService.exit(this)
            Toast.makeText(this, R.string.service_stopped, Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    // ------------------------------------------------------------------
    // App chooser
    // ------------------------------------------------------------------

    private fun showAppChooser() {
        setContentView(R.layout.activity_main)
        rootLayout = findViewById(R.id.rootLayout)
        applyWindowInsets(rootLayout)

        appListView = findViewById(R.id.appListView)
        searchEditText = findViewById(R.id.searchEditText)
        showPackageNameCheckbox = findViewById(R.id.showPackageNameCheckbox)

        val pm = packageManager
        allApps = pm.getInstalledApplications(0)
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { AppInfo(pm.getApplicationLabel(it).toString(), it.packageName) }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }

        displayApps = allApps.toMutableList()

        adapter = AppListAdapter()
        appListView.adapter = adapter

        appListView.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            val selected = displayApps[position]
            // The chooser adds an app to the watched set (Dasher and Uber stay optional).
            TrackedApps.add(this, selected.packageName)

            Toast.makeText(this, getString(R.string.now_tracking, selected.label), Toast.LENGTH_SHORT)
                .show()
            startFloatingService()
        }

        searchEditText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                filterApps(s?.toString().orEmpty())
            }
        })

        showPackageNameCheckbox.setOnCheckedChangeListener { _, _ ->
            adapter.notifyDataSetChanged()
            filterApps(searchEditText.text?.toString().orEmpty())
        }

        // Cursor lands in the search box with the keyboard up, ready to type.
        searchEditText.requestFocus()
        searchEditText.post {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE)
                as android.view.inputmethod.InputMethodManager
            // Flags are ignored on API 30+; 0 works across versions.
            imm.showSoftInput(searchEditText, 0)
        }
    }

    private fun filterApps(query: String) {
        val q = query.trim().lowercase(Locale.getDefault())
        displayApps.clear()
        displayApps.addAll(
            allApps.filter {
                q.isEmpty() ||
                    it.label.lowercase(Locale.getDefault()).contains(q) ||
                    it.packageName.lowercase(Locale.getDefault()).contains(q)
            }
        )
        adapter.notifyDataSetChanged()
    }

    private fun applyWindowInsets(rootLayout: View) {
        val paddingLeft = rootLayout.paddingLeft
        val paddingTop = rootLayout.paddingTop
        val paddingRight = rootLayout.paddingRight
        val paddingBottom = rootLayout.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                paddingLeft + bars.left,
                paddingTop + bars.top,
                paddingRight + bars.right,
                paddingBottom + bars.bottom
            )
            insets
        }
    }

    private data class AppInfo(val label: String, val packageName: String)

    private inner class AppListAdapter :
        ArrayAdapter<AppInfo>(this, R.layout.list_item_app, displayApps) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView
                ?: LayoutInflater.from(context).inflate(R.layout.list_item_app, parent, false)
            val appInfo = getItem(position) ?: return view

            view.findViewById<TextView>(R.id.appNameTextView).text = appInfo.label
            view.findViewById<TextView>(R.id.packageNameTextView).apply {
                text = appInfo.packageName
                visibility =
                    if (showPackageNameCheckbox.isChecked) View.VISIBLE else View.GONE
            }
            return view
        }
    }

    // ------------------------------------------------------------------
    // Permissions & service startup
    // ------------------------------------------------------------------

    private fun checkAndRequestPermissions() {
        if (!Settings.canDrawOverlays(this)) {
            settingsResultLauncher.launch(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        val pending = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (pending.isNotEmpty()) {
            runtimePermissionLauncher.launch(pending.toTypedArray())
            return
        }

        continuePermissionFlow()
    }

    private fun continuePermissionFlow() {
        if (!hasUsageStatsPermission()) {
            settingsResultLauncher.launch(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    .apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
            )
            return
        }

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
            settingsResultLauncher.launch(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            return
        }

        startFloatingService()
    }

    private fun startFloatingService() {
        getSharedPreferences(FloatingButtonApp.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(FloatingButtonApp.KEY_MONITORING_ON, true)
            .apply()
        ContextCompat.startForegroundService(this, Intent(this, FloatingService::class.java))
        finish()
    }

    private fun isNotificationListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(
            contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        return flat.contains(packageName)
    }

    private fun hasUsageStatsPermission(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    // ------------------------------------------------------------------
    // Keep-alive app selection (checkbox list of installed apps)
    // ------------------------------------------------------------------

    private fun showKeepAliveAppSelector() {
        setContentView(R.layout.activity_keep_alive_apps)
        val root = findViewById<View>(R.id.keepAliveRootLayout)
        applyWindowInsets(root)

        val listView = findViewById<ListView>(R.id.keepAliveAppListView)
        val search = findViewById<EditText>(R.id.keepAliveSearchEditText)
        val showPackageBox = findViewById<CheckBox>(R.id.keepAliveShowPackageCheckbox)

        val pm = packageManager
        val tracked = TrackedApps.get(this)
        val entries = pm.getInstalledApplications(0)
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { AppInfo(pm.getApplicationLabel(it).toString(), it.packageName) }
            .sortedBy { it.label.lowercase(Locale.getDefault()) }

        // Mutable selection state; the backing set is the current tracked set.
        val selected = tracked.toMutableSet()
        val display = entries.toMutableList()

        val adapter = object : ArrayAdapter<AppInfo>(this, R.layout.list_item_trackable_app, display) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = convertView
                    ?: LayoutInflater.from(context).inflate(R.layout.list_item_trackable_app, parent, false)
                val info = getItem(position) ?: return view
                view.findViewById<TextView>(R.id.trackableAppNameTextView).text = info.label
                view.findViewById<TextView>(R.id.trackablePackageNameTextView).apply {
                    text = info.packageName
                    visibility = if (showPackageBox.isChecked) View.VISIBLE else View.GONE
                }
                view.findViewById<CheckBox>(R.id.trackableAppCheckbox).isChecked =
                    selected.contains(info.packageName)
                return view
            }
        }
        listView.adapter = adapter

        // Tapping a row toggles its keep-alive checkbox. The checkbox itself
        // is non-clickable, so the click can never fall through to a launch;
        // a single toggle handler owns the state and the save.
        fun toggleApp(info: AppInfo) {
            if (selected.contains(info.packageName)) {
                // Never allow emptying the selection: keep-alive needs at
                // least one app.
                if (selected.size <= 1) {
                    Toast.makeText(this, R.string.keep_alive_none_selected, Toast.LENGTH_SHORT).show()
                    return
                }
                selected -= info.packageName
            } else {
                selected += info.packageName
            }
            TrackedApps.save(this, selected)
            adapter.notifyDataSetChanged()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            toggleApp(display[position])
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim()?.lowercase(Locale.getDefault()).orEmpty()
                val filtered = entries.filter {
                    q.isEmpty() ||
                        it.label.lowercase(Locale.getDefault()).contains(q) ||
                        it.packageName.lowercase(Locale.getDefault()).contains(q)
                }
                // Mutate the adapter's backing list in place: the adapter
                // captured the original instance, so reassigning the
                // variable would leave it rendering the unfiltered list.
                display.clear()
                display.addAll(filtered)
                adapter.notifyDataSetChanged()
            }
        })

        showPackageBox.setOnCheckedChangeListener { _, _ ->
            adapter.notifyDataSetChanged()
        }

        // The selection is saved on every toggle and keep-alive re-reads
        // prefs each cycle, so no service restart is needed. Back returns
        // to the menu; tapping empty space must NOT close the screen.
    }

    companion object {
        const val EXTRA_CHOOSE_APP_MODE = "choose_app_mode"
        const val EXTRA_MENU_MODE = "menu_mode"
        const val EXTRA_KEEP_ALIVE_APPS_MODE = "keep_alive_apps_mode"
    }
}
