package com.xayah.core.datastore

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.xayah.core.model.CompressionType
import com.xayah.core.model.KillAppOption
import com.xayah.core.model.SelectionType
import com.xayah.core.model.ThemeType
import com.xayah.core.model.util.of
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first

// -----------------------------------------Keys-----------------------------------------
val KeyBackupSavePath = stringPreferencesKey("backup_save_path")
val KeyAppVersionName = stringPreferencesKey("app_version_name")
val KeyCloudActivatedAccountName = stringPreferencesKey("cloud_activated_account_name")
val KeyLoadedIconMD5 = stringPreferencesKey("loaded_icon_md5")
fun keyLoadedIconMD5(accountId: String) = stringPreferencesKey("loaded_icon_md5_$accountId")
val KeySelectionType = stringPreferencesKey("selection_type")
val KeyThemeType = stringPreferencesKey("theme_type")
val KeyCustomSUFile = stringPreferencesKey("custom_su_file")
val KeyKillAppOption = stringPreferencesKey("kill_app_option")
val KeyLanguage = stringPreferencesKey("language")
val KeyResticRepoPath = stringPreferencesKey("restic_repo_path")
val KeyResticPassword = stringPreferencesKey("restic_password")
val KeyResticPasswordless = booleanPreferencesKey("restic_passwordless")
// 当前密码为空时留给旧版云端账户的回退密码；只保存最近一次非空本地密码，不压过当前密码。
val KeyResticLegacyPassword = stringPreferencesKey("restic_legacy_password")
val KeyResticRepoConfigId = stringPreferencesKey("restic_repo_config_id")
val KeyResticOtgRepoPath = stringPreferencesKey("restic_otg_repo_path")
val KeyResticOtgPassword = stringPreferencesKey("restic_otg_password")
val KeyResticOtgPasswordless = booleanPreferencesKey("restic_otg_passwordless")
val KeyResticOtgRepoConfigId = stringPreferencesKey("restic_otg_repo_config_id")
val KeyRestoreUserMap = stringPreferencesKey("restore_user_map")

// -----------------------------------------Read-----------------------------------------
fun Context.readCompressionType() = readStoreString(key = KeyCompressionType, defValue = "").map { CompressionType.of(it) }
fun Context.readAppVersionName() = readStoreString(key = KeyAppVersionName, defValue = "")
fun Context.readCloudActivatedAccountName() = readStoreString(key = KeyCloudActivatedAccountName, defValue = "")
fun Context.readLoadedIconMD5() = readStoreString(key = KeyLoadedIconMD5, defValue = "")
fun Context.readSelectionType() = readStoreString(key = KeySelectionType, defValue = "").map { SelectionType.of(it) }
fun Context.readThemeType() = readStoreString(key = KeyThemeType, defValue = "").map { ThemeType.of(it) }
fun Context.readKillAppOption() = readStoreString(key = KeyKillAppOption, defValue = "").map { KillAppOption.of(it) }
fun Context.readLanguage() = readStoreString(key = KeyLanguage, defValue = ConstantUtil.LANGUAGE_SYSTEM)
suspend fun Context.readResticRepoPath(): String? = readStoreString(key = KeyResticRepoPath, defValue = "").first().takeIf { it.isNotEmpty() }
suspend fun Context.readResticPassword(): String? = dataStore.data.first().readStoredResticPassword()

/**
 * 云端旧账户的兼容回退专用：忽略本地仓库的「无密码」标志。
 * 当前本地密码非空时以当前密码为准；只有当前为空（改为无密码或已清除）时，才回退到
 * [saveStoredResticPassword] / [clearStoredResticPassword] 在清空前保留的最近一次非空密码。
 */
suspend fun Context.readLegacyResticPassword(): String? = dataStore.data.first().readStoredLegacyResticPassword()
suspend fun Context.readLoadedIconMD5(accountId: String): String = readStoreString(key = keyLoadedIconMD5(accountId), defValue = "").first()
suspend fun Context.readResticRepoConfigId(): String? = readStoreString(key = KeyResticRepoConfigId, defValue = "").first().takeIf { it.isNotEmpty() }
fun Context.readBackupSavePathSaved() = readStoreString(key = KeyBackupSavePath, defValue = "").map { it.isNotEmpty() }
fun Context.readBackupSavePath() = readStoreString(key = KeyBackupSavePath, defValue = ConstantUtil.DEFAULT_PATH)
fun Context.readCustomSUFile() = readStoreString(key = KeyCustomSUFile, defValue = "su")
suspend fun Context.readResticOtgRepoPath(): String? =
    readStoreString(key = KeyResticOtgRepoPath, defValue = "").first().takeIf { it.isNotEmpty() }
suspend fun Context.readResticOtgPassword(): String? = dataStore.data.first().readStoredResticOtgPassword()
suspend fun Context.readResticOtgRepoConfigId(): String? =
    readStoreString(key = KeyResticOtgRepoConfigId, defValue = "").first().takeIf { it.isNotEmpty() }
suspend fun Context.readRestoreUserMap(): String =
    readStoreString(key = KeyRestoreUserMap, defValue = "").first()

// -----------------------------------------Write-----------------------------------------
suspend fun Context.saveCompressionType(value: CompressionType) = saveStoreString(key = KeyCompressionType, value = value.type.trim())
suspend fun Context.saveAppVersionName() = saveStoreString(key = KeyAppVersionName, value = getCurrentAppVersionName())
suspend fun Context.saveCloudActivatedAccountName(value: String) = saveStoreString(key = KeyCloudActivatedAccountName, value = value.trim())
suspend fun Context.saveLoadedIconMD5(value: String) = saveStoreString(key = KeyLoadedIconMD5, value = value.trim())
suspend fun Context.saveLoadedIconMD5(accountId: String, value: String) = saveStoreString(key = keyLoadedIconMD5(accountId), value = value.trim())
suspend fun Context.saveSelectionType(value: SelectionType) = saveStoreString(key = KeySelectionType, value = value.name.trim())
suspend fun Context.saveThemeType(value: ThemeType) = saveStoreString(key = KeyThemeType, value = value.name.trim())
suspend fun Context.saveBackupSavePath(value: String) = saveStoreString(key = KeyBackupSavePath, value = value.trim())
suspend fun Context.saveCustomSUFile(value: String) = saveStoreString(key = KeyCustomSUFile, value = value.trim())
suspend fun Context.saveKillAppOption(value: KillAppOption) = saveStoreString(key = KeyKillAppOption, value = value.name.trim())
suspend fun Context.saveLanguage(value: String) = saveStoreString(key = KeyLanguage, value = value.trim())
suspend fun Context.saveResticRepoPath(value: String) = saveStoreString(key = KeyResticRepoPath, value = value)
suspend fun Context.saveResticPassword(value: String) {
    dataStore.edit { settings -> settings.saveStoredResticPassword(value) }
}
suspend fun Context.saveResticRepoConfigId(value: String) = saveStoreString(key = KeyResticRepoConfigId, value = value)
suspend fun Context.saveResticOtgRepoPath(value: String) = saveStoreString(key = KeyResticOtgRepoPath, value = value)
suspend fun Context.saveResticOtgPassword(value: String) {
    dataStore.edit { settings -> settings.saveStoredResticOtgPassword(value) }
}
// 清除当前仓库密码用：与「保存空密码」区分，同时清掉无密码标志，避免删除后仍被当成无密码仓库。
// 刻意不清理 KeyResticLegacyPassword：旧云端账户的兼容回退不应因本地仓库被删除/重建而失效。
suspend fun Context.clearResticPassword() {
    dataStore.edit { settings -> settings.clearStoredResticPassword() }
}
suspend fun Context.clearResticOtgPassword() {
    dataStore.edit { settings -> settings.clearStoredResticOtgPassword() }
}
suspend fun Context.saveActiveResticRepository(repoPath: String, password: String) {
    dataStore.edit { settings -> settings.saveStoredActiveResticRepository(repoPath, password) }
}
suspend fun Context.clearActiveResticRepository() {
    dataStore.edit { settings -> settings.clearStoredActiveResticRepository() }
}
suspend fun Context.clearOtgResticRepository() {
    dataStore.edit { settings -> settings.clearStoredOtgResticRepository() }
}
suspend fun Context.saveResticOtgRepoConfigId(value: String) = saveStoreString(key = KeyResticOtgRepoConfigId, value = value)
suspend fun Context.saveRestoreUserMap(value: String) = saveStoreString(key = KeyRestoreUserMap, value = value)

// -----------------------------------------Restic password state-----------------------------------------
// 下面几个内部函数只操作一份 Preferences 快照 / 同一个 MutablePreferences 事务，
// 让「密码、无密码标志、旧版回退密码」三类字段的读写保持原子一致，也便于纯 JVM 单测。

/** 已登记为无密码仓库时返回空串（非 null），调用方的 `?: "databackup_default"` 不会生效。 */
internal fun Preferences.readStoredResticPassword(): String? {
    if (this[KeyResticPasswordless] ?: false) return ""
    return this[KeyResticPassword].orEmpty().takeIf { it.isNotEmpty() }
}

/** 当前密码非空时优先使用；当前为空时才回退到清空前保留的最近一次非空密码（仅用于旧版云端账户）。 */
internal fun Preferences.readStoredLegacyResticPassword(): String? {
    val current = this[KeyResticPassword].orEmpty()
    if (current.isNotEmpty()) return current
    val preserved = this[KeyResticLegacyPassword].orEmpty()
    return preserved.takeIf { it.isNotEmpty() }
}

/** 同 [readStoredResticPassword]：无密码的 OTG 仓库返回空串而不是 null，避免被回退成默认密码。 */
internal fun Preferences.readStoredResticOtgPassword(): String? {
    if (this[KeyResticOtgPasswordless] ?: false) return ""
    return this[KeyResticOtgPassword].orEmpty().takeIf { it.isNotEmpty() }
}

/**
 * 把清空前的当前非空密码留作旧版云端账户的回退密码；每次变为空/清除时更新为最近一次非空密码，
 * 避免最早的历史密码永久压过用户后来实际使用的密码。
 * 调用方必须与清空 / 改写当前密码放在同一个 DataStore edit 事务内。
 */
private fun MutablePreferences.preserveLegacyResticPassword() {
    val previous = this[KeyResticPassword].orEmpty()
    if (previous.isNotEmpty()) this[KeyResticLegacyPassword] = previous
}

/** 原子保存仓库密码：空串表示无密码仓库，历史默认密码 databackup_default 是普通非空值。 */
internal fun MutablePreferences.saveStoredResticPassword(value: String) {
    if (value.isEmpty()) preserveLegacyResticPassword()
    this[KeyResticPassword] = value
    this[KeyResticPasswordless] = value.isEmpty()
}

/** 与「保存空密码」区分：清空当前密码并撤掉无密码标志；清空前同样把历史密码迁入旧版回退键。 */
internal fun MutablePreferences.clearStoredResticPassword() {
    preserveLegacyResticPassword()
    this[KeyResticPassword] = ""
    this[KeyResticPasswordless] = false
}

internal fun MutablePreferences.saveStoredResticOtgPassword(value: String) {
    this[KeyResticOtgPassword] = value
    this[KeyResticOtgPasswordless] = value.isEmpty()
}

internal fun MutablePreferences.clearStoredResticOtgPassword() {
    this[KeyResticOtgPassword] = ""
    this[KeyResticOtgPasswordless] = false
}

/** 仓库路径与密码状态可能被并发读取，必须同一次事务写入，避免「新路径 + 旧密码」的中间态。 */
internal fun MutablePreferences.saveStoredActiveResticRepository(repoPath: String, password: String) {
    this[KeyResticRepoPath] = repoPath
    saveStoredResticPassword(password)
}

/** 删除/清空本地仓库时，路径、密码状态与 configId 一次性清干净。 */
internal fun MutablePreferences.clearStoredActiveResticRepository() {
    this[KeyResticRepoPath] = ""
    clearStoredResticPassword()
    this[KeyResticRepoConfigId] = ""
}

internal fun MutablePreferences.clearStoredOtgResticRepository() {
    this[KeyResticOtgRepoPath] = ""
    clearStoredResticOtgPassword()
    this[KeyResticOtgRepoConfigId] = ""
}
