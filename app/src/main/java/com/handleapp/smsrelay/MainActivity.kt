package com.handleapp.smsrelay

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.button.MaterialButton
import com.handleapp.smsrelay.databinding.ActivityMainBinding
import com.handleapp.smsrelay.databinding.PageLogBinding
import com.handleapp.smsrelay.databinding.PageSettingsBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var logPage: PageLogBinding
    private lateinit var settingsPage: PageSettingsBinding
    private lateinit var eventAdapter: EventListAdapter
    private lateinit var prefs: Prefs

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissionStatus()
        syncMonitorService()
    }

    private val eventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshEvents()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        logPage = binding.pageLog
        settingsPage = binding.pageSettings
        prefs = Prefs(this)
        eventAdapter = EventListAdapter { prefs.allKeywords }
        logPage.rvEvents.layoutManager = LinearLayoutManager(this)
        logPage.rvEvents.adapter = eventAdapter
        NotifyHelper.ensureChannel(this)

        bindSettingsForm()
        setupBottomNav()
        setupListeners()

        refreshPermissionStatus()
        SmsNotifyListener.ensureBound(this)
        refreshNotifyStatus()
        refreshEvents()
        syncMonitorService()
        showTab(R.id.nav_log)
    }

    private fun bindSettingsForm() {
        settingsPage.etBaseUrl.setText(prefs.baseUrl)
        settingsPage.etReportPhone.setText(prefs.reportPhone)
        settingsPage.etWebhook.setText(prefs.webhookUrl)
        settingsPage.etKeywordGroups.setText(prefs.keywordGroupsText)
        settingsPage.switchListening.isChecked = prefs.listeningEnabled
        settingsPage.switchOtp.isChecked = prefs.otpEnabled
        settingsPage.switchApiReport.isChecked = prefs.apiReportEnabled
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        binding.bottomNav.selectedItemId = R.id.nav_log
    }

    private fun showTab(itemId: Int) {
        val showLog = itemId == R.id.nav_log
        logPage.root.visibility = if (showLog) View.VISIBLE else View.GONE
        settingsPage.root.visibility = if (showLog) View.GONE else View.VISIBLE
        title = if (showLog) "日志" else "设置"
        if (showLog) {
            hideKeyboard()
            refreshEvents()
        } else {
            refreshNotifyStatus()
            refreshPermissionStatus()
        }
    }

    private fun setupListeners() {
        settingsPage.btnBattery.setOnClickListener { openBatterySettings() }
        settingsPage.btnSave.setOnClickListener { saveSettings() }
        settingsPage.btnInputMethod.setOnClickListener { openInputMethodSettings() }
        settingsPage.btnNotifyAccess.setOnClickListener {
            if (SmsNotifyListener.isEnabled(this) && !SmsNotifyListener.connected) {
                SmsNotifyListener.requestRebindSafe(this)
                Toast.makeText(this, "已请求重连通知监听", Toast.LENGTH_SHORT).show()
                settingsPage.root.postDelayed({ refreshNotifyStatus() }, 800)
            } else {
                SmsNotifyListener.openSettings(this)
            }
        }
        wireSoftKeyboard(settingsPage.etBaseUrl)
        wireSoftKeyboard(settingsPage.etReportPhone)
        wireSoftKeyboard(settingsPage.etWebhook)
        wireSoftKeyboard(settingsPage.etKeywordGroups)

        settingsPage.btnTestWebhook.setOnClickListener { testSubmit() }
        logPage.btnClearLog.setOnClickListener {
            EventStore.clear(this)
            refreshEvents()
        }

        settingsPage.switchListening.setOnCheckedChangeListener { _, checked ->
            prefs.listeningEnabled = checked
            syncMonitorService()
        }
        settingsPage.switchOtp.setOnCheckedChangeListener { _, checked ->
            prefs.otpEnabled = checked
        }
        settingsPage.switchApiReport.setOnCheckedChangeListener { _, checked ->
            prefs.apiReportEnabled = checked
        }
    }

    override fun onResume() {
        super.onResume()
        SmsNotifyListener.ensureBound(this)
        refreshNotifyStatus()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(EventStore.ACTION_EVENTS_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(eventsReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(eventsReceiver, filter)
        }
        refreshEvents()
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(eventsReceiver)
    }

    private fun neededPermissions(): List<Pair<String, String>> {
        val list = mutableListOf(
            Manifest.permission.RECEIVE_SMS to "接收短信",
            Manifest.permission.READ_SMS to "读取短信",
            Manifest.permission.READ_PHONE_STATE to "读取手机状态",
            Manifest.permission.READ_PHONE_NUMBERS to "读取本机号码"
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS to "发送通知")
        }
        return list
    }

    private fun hasSmsPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_SMS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun refreshPermissionStatus() {
        val container = settingsPage.llPermissionItems
        container.removeAllViews()
        neededPermissions().forEach { (perm, label) ->
            val ok = ContextCompat.checkSelfPermission(this, perm) ==
                PackageManager.PERMISSION_GRANTED
            val btn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                text = if (ok) "$label · 已授权" else "申请$label"
                isEnabled = !ok
                if (!ok) {
                    setOnClickListener { permissionLauncher.launch(perm) }
                }
            }
            container.addView(btn)
        }
    }

    private fun refreshNotifyStatus() {
        val on = SmsNotifyListener.isEnabled(this)
        val bound = SmsNotifyListener.connected
        settingsPage.tvNotifyStatus.text = when {
            on && bound -> "通知使用权: 已开启且已连接"
            on && !bound -> "通知使用权: 已开启但未连接（已尝试重连，可关开一次权限）"
            else -> "通知使用权: 未开启 ← 小米读收件箱常为 0 条，请开启后测新短信"
        }
        settingsPage.btnNotifyAccess.text = when {
            on && !bound -> "重连通知监听"
            on -> "打开通知使用权设置"
            else -> "开启通知使用权"
        }
    }

    private fun syncMonitorService() {
        if (prefs.listeningEnabled && hasSmsPermission()) {
            SmsMonitorService.start(this)
        } else {
            SmsMonitorService.stop(this)
        }
    }

    private fun saveSettings() {
        prefs.baseUrl = settingsPage.etBaseUrl.text?.toString().orEmpty()
        prefs.reportPhone = settingsPage.etReportPhone.text?.toString().orEmpty()
        prefs.webhookUrl = settingsPage.etWebhook.text?.toString().orEmpty()
        prefs.keywordGroupsText = settingsPage.etKeywordGroups.text?.toString().orEmpty()
        settingsPage.etKeywordGroups.setText(prefs.keywordGroupsText)
        prefs.listeningEnabled = settingsPage.switchListening.isChecked
        prefs.otpEnabled = settingsPage.switchOtp.isChecked
        prefs.apiReportEnabled = settingsPage.switchApiReport.isChecked
        settingsPage.etBaseUrl.setText(prefs.baseUrl)
        syncMonitorService()
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show()
    }

    private fun testSubmit() {
        saveSettings()
        val phone = prefs.reportPhone.ifBlank {
            SimInfoHelper.allLineNumbers(this).firstOrNull().orEmpty()
        }.ifBlank { "13800138000" }
        val remark = "【抖音】您的手机号$phone 验证码 654321，5分钟内有效。"
        val identified = SmsMatcher.extractPhone(remark) ?: phone
        val sourceName = "抖音"
        val code = "654321"
        EventStore.clearDedupe()
        Toast.makeText(this, "正在测试 API 上报…", Toast.LENGTH_SHORT).show()
        SmsApiClient.submitAsync(
            baseUrl = prefs.baseUrl,
            phone = identified,
            codeText = code,
            sourceName = sourceName,
            remark = remark
        ) { apiResult ->
            val parts = mutableListOf("API:${apiResult.summary}")
            fun done() {
                runOnUiThread {
                    EventStore.add(
                        this,
                        RelayEvent(
                            timeMs = System.currentTimeMillis(),
                            from = "TEST",
                            body = remark,
                            simSummary = "测试上报",
                            reason = "手动测试",
                            code = code,
                            phone = identified,
                            sourceName = sourceName,
                            webhookResult = parts.joinToString(" | ")
                        )
                    )
                    showTab(R.id.nav_log)
                    binding.bottomNav.selectedItemId = R.id.nav_log
                    refreshEvents()
                    Toast.makeText(this, parts.joinToString("\n"), Toast.LENGTH_LONG).show()
                }
            }
            if (prefs.webhookUrl.isNotBlank()) {
                val text = WebhookClient.buildMessage(
                    simSummary = "测试上报",
                    from = "TEST",
                    reason = "手动测试",
                    code = code,
                    phone = identified,
                    body = remark
                )
                WebhookClient.postAsync(prefs.webhookUrl, text) { wh ->
                    parts.add("飞书:$wh")
                    done()
                }
            } else {
                done()
            }
        }
    }

    private fun refreshEvents() {
        val events = EventStore.list(this).take(5)
        if (events.isEmpty()) {
            logPage.rvEvents.visibility = View.GONE
            logPage.tvEmpty.visibility = View.VISIBLE
            eventAdapter.submit(emptyList())
            return
        }
        logPage.tvEmpty.visibility = View.GONE
        logPage.rvEvents.visibility = View.VISIBLE
        eventAdapter.submit(events)
    }

    private fun openBatterySettings() {
        try {
            val pm = getSystemService(PowerManager::class.java)
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } catch (_: Exception) {
            Toast.makeText(this, "请手动到系统设置关闭电池优化", Toast.LENGTH_LONG).show()
        }
    }

    private fun wireSoftKeyboard(editText: EditText) {
        editText.showSoftInputOnFocus = true
        editText.setOnClickListener { showKeyboard(editText) }
        editText.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) showKeyboard(v as EditText)
        }
    }

    private fun showKeyboard(editText: EditText) {
        editText.isFocusableInTouchMode = true
        editText.requestFocus()
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun openInputMethodSettings() {
        try {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        } catch (_: Exception) {
            try {
                val imm = getSystemService(InputMethodManager::class.java)
                imm?.showInputMethodPicker()
            } catch (_: Exception) {
                Toast.makeText(
                    this,
                    "请到系统设置 → 输入法，启用系统键盘或关闭熊猫键盘悬浮提示",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
