package com.shike.rec

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat

/**
 * 设置页系统与合规模块：环境体检、存储目录与存档格式、关于拾刻与离线法律协议。
 */
internal class SettingsSystemSections(
    private val activity: Activity,
    private val onPickFolder: () -> Unit,
    private val onFolderChanged: () -> Unit
) {

    private lateinit var pillTopEnvStatus: LinearLayout
    private lateinit var dotTopEnv: View
    private lateinit var tvTopEnvCount: TextView

    private lateinit var headerPermissions: LinearLayout
    private lateinit var tvPermHeaderSummary: TextView
    private lateinit var arrowPermissions: ImageView
    private lateinit var contentPermissions: LinearLayout
    private lateinit var pillPermMic: LinearLayout
    private lateinit var dotPermMic: View
    private lateinit var pillPermNotify: LinearLayout
    private lateinit var dotPermNotify: View
    private lateinit var pillPermAccessibility: LinearLayout
    private lateinit var dotPermAccessibility: View
    private lateinit var pillPermBattery: LinearLayout
    private lateinit var dotPermBattery: View
    private lateinit var btnQuickGrantMissing: TextView
    private lateinit var btnAppPerms: LinearLayout

    private lateinit var headerStorage: LinearLayout
    private lateinit var tvStorageHeaderSummary: TextView
    private lateinit var arrowStorage: ImageView
    private lateinit var contentStorage: LinearLayout
    private lateinit var rgArchiveFormat: RadioGroup
    private lateinit var tvStorageDetail: TextView
    private lateinit var btnChooseFolder: TextView
    private lateinit var btnResetFolder: TextView

    private lateinit var headerAbout: LinearLayout
    private lateinit var tvAboutHeaderSummary: TextView
    private lateinit var arrowAbout: ImageView
    private lateinit var contentAbout: LinearLayout
    private lateinit var dotAboutZeroNet: View
    private lateinit var tvAboutZeroNetStatus: TextView
    private lateinit var btnAboutTerms: LinearLayout
    private lateinit var btnAboutPrivacy: LinearLayout
    private lateinit var btnAboutLicenses: LinearLayout
    private lateinit var btnAboutHomepage: LinearLayout
    private lateinit var tvAboutHomepageDisplay: TextView
    private lateinit var tvAboutFooterVersion: TextView
    private lateinit var tvAboutFooterCopyright: TextView

    private var activeAboutDocDialog: Dialog? = null
    private var userToggledPermissions = false

    fun bindViews(root: View) {
        pillTopEnvStatus = root.findViewById(R.id.pillTopEnvStatus)
        dotTopEnv = root.findViewById(R.id.dotTopEnv)
        tvTopEnvCount = root.findViewById(R.id.tvTopEnvCount)

        bindPermissionViews(root)
        bindStorageViews(root)
        bindAboutViews(root)
    }

    private fun bindPermissionViews(root: View) {
        headerPermissions = root.findViewById(R.id.headerPermissions)
        tvPermHeaderSummary = root.findViewById(R.id.tvPermHeaderSummary)
        arrowPermissions = root.findViewById(R.id.arrowPermissions)
        contentPermissions = root.findViewById(R.id.contentPermissions)
        pillPermMic = root.findViewById(R.id.pillPermMic)
        dotPermMic = root.findViewById(R.id.dotPermMic)
        pillPermNotify = root.findViewById(R.id.pillPermNotify)
        dotPermNotify = root.findViewById(R.id.dotPermNotify)
        pillPermAccessibility = root.findViewById(R.id.pillPermAccessibility)
        dotPermAccessibility = root.findViewById(R.id.dotPermAccessibility)
        pillPermBattery = root.findViewById(R.id.pillPermBattery)
        dotPermBattery = root.findViewById(R.id.dotPermBattery)
        btnQuickGrantMissing = root.findViewById(R.id.btnQuickGrantMissing)
        btnAppPerms = root.findViewById(R.id.btnAppPerms)
    }

    private fun bindStorageViews(root: View) {
        headerStorage = root.findViewById(R.id.headerStorage)
        tvStorageHeaderSummary = root.findViewById(R.id.tvStorageHeaderSummary)
        arrowStorage = root.findViewById(R.id.arrowStorage)
        contentStorage = root.findViewById(R.id.contentStorage)
        rgArchiveFormat = root.findViewById(R.id.rgArchiveFormat)
        tvStorageDetail = root.findViewById(R.id.tvStorageDetail)
        btnChooseFolder = root.findViewById(R.id.btnChooseFolder)
        btnResetFolder = root.findViewById(R.id.btnResetFolder)
    }

    private fun bindAboutViews(root: View) {
        headerAbout = root.findViewById(R.id.headerAbout)
        tvAboutHeaderSummary = root.findViewById(R.id.tvAboutHeaderSummary)
        arrowAbout = root.findViewById(R.id.arrowAbout)
        contentAbout = root.findViewById(R.id.contentAbout)
        dotAboutZeroNet = root.findViewById(R.id.dotAboutZeroNet)
        tvAboutZeroNetStatus = root.findViewById(R.id.tvAboutZeroNetStatus)
        btnAboutTerms = root.findViewById(R.id.btnAboutTerms)
        btnAboutPrivacy = root.findViewById(R.id.btnAboutPrivacy)
        btnAboutLicenses = root.findViewById(R.id.btnAboutLicenses)
        btnAboutHomepage = root.findViewById(R.id.btnAboutHomepage)
        tvAboutHomepageDisplay = root.findViewById(R.id.tvAboutHomepageDisplay)
        tvAboutFooterVersion = root.findViewById(R.id.tvAboutFooterVersion)
        tvAboutFooterCopyright = root.findViewById(R.id.tvAboutFooterCopyright)
    }

    fun setup(
        settingsContainer: LinearLayout,
        isSyncing: () -> Boolean,
        onTopEnvClick: () -> Unit
    ) {
        pillTopEnvStatus.setOnClickListener {
            onTopEnvClick()
            SettingsSectionWidgets.setSectionExpandedImmediate(contentPermissions, arrowPermissions, true)
        }
        SettingsSectionWidgets.setSectionExpandedImmediate(contentAbout, arrowAbout, expanded = false)
        headerPermissions.setOnClickListener {
            userToggledPermissions = true
            SettingsSectionWidgets.toggleSection(settingsContainer, contentPermissions, arrowPermissions)
        }
        headerStorage.setOnClickListener {
            SettingsSectionWidgets.toggleSection(settingsContainer, contentStorage, arrowStorage)
        }
        headerAbout.setOnClickListener {
            SettingsSectionWidgets.toggleSection(settingsContainer, contentAbout, arrowAbout)
        }
        setupPermissionActions()
        setupStorageAndFormatControls(isSyncing)
        setupAboutControls()
        refreshAbout()
    }

    private fun setupPermissionActions() {
        val requestRuntime = View.OnClickListener {
            if (!SystemEnvHelper.requestMissingRuntimePermissions(activity)) {
                Toast.makeText(activity, "麦克风与通知已开启", Toast.LENGTH_SHORT).show()
            }
        }
        pillPermMic.setOnClickListener(requestRuntime)
        pillPermNotify.setOnClickListener(requestRuntime)
        pillPermAccessibility.setOnClickListener {
            PorcelainFormatters.startActivitySafely(
                activity,
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                "无法打开无障碍设置"
            )
        }
        pillPermBattery.setOnClickListener { SettingsSectionWidgets.openBatteryWhitelist(activity) }
        btnQuickGrantMissing.setOnClickListener { grantNextMissingPermission() }
        btnAppPerms.setOnClickListener { SettingsSectionWidgets.openAppDetailsSettings(activity) }
    }

    private fun grantNextMissingPermission() {
        val health = SystemEnvHelper.inspectEnvHealth(activity)
        when {
            !health.hasMic || !health.hasNotify ->
                SystemEnvHelper.requestMissingRuntimePermissions(activity)
            !health.hasAccessibility ->
                PorcelainFormatters.startActivitySafely(
                    activity,
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
                    "无法打开无障碍设置"
                )
            !health.ignoringBattery ->
                SettingsSectionWidgets.openBatteryWhitelist(activity)
        }
    }

    private fun setupStorageAndFormatControls(isSyncing: () -> Boolean) {
        SettingsSectionWidgets.bindRadioGroup(
            activity = activity,
            group = rgArchiveFormat,
            options = RecordingSpecCatalog.formatRadioOptions,
            selectedValue = ShiKePrefs.getArchiveFormat(activity),
            guard = isSyncing
        ) { selected ->
            ShiKePrefs.setArchiveFormat(activity, selected)
            refreshStorage()
        }
        btnChooseFolder.setOnClickListener { onPickFolder() }
        btnResetFolder.setOnClickListener {
            RecordingStorage.resetToDefaultDirectory(activity)
            refreshStorage()
            onFolderChanged()
            Toast.makeText(activity, "已恢复默认目录", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setupAboutControls() {
        btnAboutTerms.setOnClickListener { openAboutLegalDoc(LegalDocType.TERMS_OF_USE) }
        btnAboutPrivacy.setOnClickListener { openAboutLegalDoc(LegalDocType.PRIVACY_OFFLINE) }
        btnAboutLicenses.setOnClickListener { openAboutLegalDoc(LegalDocType.OPEN_SOURCE_NOTICES) }
        btnAboutHomepage.setOnClickListener {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("ShiKe Homepage", LegalDocs.PROJECT_HOMEPAGE_URL))
            Toast.makeText(activity, "已复制开源主页地址", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAboutLegalDoc(docType: LegalDocType) {
        dismissAboutDocDialog()
        activeAboutDocDialog = PorcelainDialogs.showLegalDocumentDialog(activity, docType)
    }

    private fun dismissAboutDocDialog() {
        runCatching { activeAboutDocDialog?.dismiss() }
        activeAboutDocDialog = null
    }

    fun syncSelections() {
        SettingsSectionWidgets.checkRadioByTag(rgArchiveFormat, ShiKePrefs.getArchiveFormat(activity))
    }

    fun refreshPermissions() {
        val health = SystemEnvHelper.inspectEnvHealth(activity)
        tvTopEnvCount.text = "${health.readyCount}/4"
        dotTopEnv.setBackgroundResource(if (health.isAllReady) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn)
        tvPermHeaderSummary.text = if (health.isAllReady) "4/4 正常" else "${health.readyCount}/4 待开启"

        dotPermMic.setBackgroundResource(if (health.hasMic) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn)
        dotPermNotify.setBackgroundResource(if (health.hasNotify) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn)
        dotPermAccessibility.setBackgroundResource(
            if (health.hasAccessibility) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn
        )
        dotPermBattery.setBackgroundResource(
            if (health.ignoringBattery) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn
        )
        btnQuickGrantMissing.visibility = if (health.isAllReady) View.GONE else View.VISIBLE
        if (!userToggledPermissions) {
            SettingsSectionWidgets.setSectionExpandedImmediate(contentPermissions, arrowPermissions, true)
        }
    }

    fun refreshStorage() {
        val rawPath = RecordingStorage.getDisplayStoragePath(activity)
        val shortPath = PorcelainFormatters.conciseStoragePath(rawPath)
        val hasCustom = RecordingStorage.hasCustomDirectory(activity)
        tvStorageHeaderSummary.text = shortPath
        tvStorageDetail.text = if (hasCustom) "自定义：$shortPath" else "默认：$shortPath"
        btnResetFolder.isEnabled = hasCustom
        btnResetFolder.alpha = if (hasCustom) 1.0f else 0.45f
    }

    fun refreshAbout() {
        val versionName = SystemEnvHelper.getAppVersionName(activity)
        val isZeroNet = SystemEnvHelper.isZeroNetworkPermissionVerified(activity)
        tvAboutHeaderSummary.text = "V$versionName · 纯本地无网"
        dotAboutZeroNet.setBackgroundResource(if (isZeroNet) R.drawable.bg_dot_ready else R.drawable.bg_dot_warn)
        tvAboutZeroNetStatus.text = if (isZeroNet) {
            "本机权限自检通过：未声明 INTERNET 联网权限 · 支持全程断网/飞行模式运行"
        } else {
            "纯本地无网架构 · 支持全程断网/飞行模式运行"
        }
        tvAboutHomepageDisplay.text = LegalDocs.PROJECT_HOMEPAGE_DISPLAY
        tvAboutFooterVersion.text =
            "拾刻 ShiKe ${SystemEnvHelper.getAppVersionDisplay(activity)} · Apache-2.0 开源"
        tvAboutFooterCopyright.text = LegalDocs.COPYRIGHT_NOTICE
    }

    fun onRequestPermissionsResult(requestCode: Int) {
        refreshPermissions()
        if (requestCode == SystemEnvHelper.REQ_CODE_RUNTIME_PERMISSIONS &&
            !AudioRecorderService.hasRecordPermission(activity)
        ) {
            val canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.RECORD_AUDIO
            )
            if (!canAskAgain) {
                Toast.makeText(activity, "请在系统权限设置中开启麦克风", Toast.LENGTH_SHORT).show()
                SettingsSectionWidgets.openAppDetailsSettings(activity)
            }
        }
    }

    fun onDestroy() {
        dismissAboutDocDialog()
    }
}
