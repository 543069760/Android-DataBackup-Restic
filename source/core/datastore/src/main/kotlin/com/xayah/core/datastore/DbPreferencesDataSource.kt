package com.xayah.core.datastore

import android.util.Log
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import com.xayah.core.model.CompressionType
import com.xayah.core.model.DEFAULT_APPS_UPDATE_TIME
import com.xayah.core.model.DEFAULT_COMPRESSION_TYPE
import com.xayah.core.model.SettingsData
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import android.content.Context
import javax.inject.Inject

val KeyCompressionType = stringPreferencesKey("compression_type")
val KeyAppsUpdateTime = longPreferencesKey("apps_update_time")
val KeyResticCompressionLevel = intPreferencesKey("restic_compression_level_int")

// COS Restic 配置键
val KeyS3ResticRepoPath = stringPreferencesKey("s3_restic_repo_path")
val KeyS3ResticPassword = stringPreferencesKey("s3_restic_password")
val KeyS3ResticInitialized = booleanPreferencesKey("s3_restic_initialized")

// AWS S3 Restic 配置键
val KeyAwsS3ResticRepoPath = stringPreferencesKey("aws_s3_restic_repo_path")
val KeyAwsS3ResticPassword = stringPreferencesKey("aws_s3_restic_password")
val KeyAwsS3ResticInitialized = booleanPreferencesKey("aws_s3_restic_initialized")

// 阿里云 OSS Restic 配置键
val KeyAliyunOssResticRepoPath = stringPreferencesKey("aliyun_oss_restic_repo_path")
val KeyAliyunOssResticPassword = stringPreferencesKey("aliyun_oss_restic_password")
val KeyAliyunOssResticInitialized = booleanPreferencesKey("aliyun_oss_restic_initialized")

// 华为云 OBS Restic 配置键
val KeyHuaweiObsResticRepoPath = stringPreferencesKey("huawei_obs_restic_repo_path")
val KeyHuaweiObsResticPassword = stringPreferencesKey("huawei_obs_restic_password")
val KeyHuaweiObsResticInitialized = booleanPreferencesKey("huawei_obs_restic_initialized")

// FTP Restic 配置键
val KeyFtpResticRepoPath = stringPreferencesKey("ftp_restic_repo_path")
val KeyFtpResticPassword = stringPreferencesKey("ftp_restic_password")
val KeyFtpResticInitialized = booleanPreferencesKey("ftp_restic_initialized")

// WebDAV Restic 配置键
val KeyWebdavResticRepoPath = stringPreferencesKey("webdav_restic_repo_path")
val KeyWebdavResticPassword = stringPreferencesKey("webdav_restic_password")
val KeyWebdavResticInitialized = booleanPreferencesKey("webdav_restic_initialized")

class DbPreferencesDataSource @Inject constructor(
    private val preferences: DataStore<Preferences>
) {
    val settingsData = preferences.data.map {
        SettingsData(
            compressionType = it[KeyCompressionType]?.let { v -> CompressionType.valueOf(v) }
                ?: DEFAULT_COMPRESSION_TYPE,
            appsUpdateTime = it[KeyAppsUpdateTime] ?: DEFAULT_APPS_UPDATE_TIME
        )
    }

    suspend fun <T> edit(key: Preferences.Key<T>, value: T) {
        preferences.edit { settings -> settings[key] = value }
    }
}

// Restic 压缩级别扩展函数
// 数值语义：-1 = auto（不设 set_compression → rustic v2 默认压缩）；0 = 关闭压缩；1..22 = 指定 zstd 级别
fun Context.readResticCompressionLevel(): Flow<Int> {
    return dataStore.data.map { preferences ->
        val level = preferences[KeyResticCompressionLevel] ?: -1
        Log.i("ResticCompression", "read compression level=$level")
        level
    }
}

suspend fun Context.saveResticCompressionLevel(level: Int) {
    Log.i("ResticCompression", "save compression level=$level")
    dataStore.edit { settings ->
        settings[KeyResticCompressionLevel] = level
    }
}

// COS Restic 配置扩展函数
suspend fun Context.saveS3ResticPassword(password: String) {
    dataStore.edit { settings ->
        settings[KeyS3ResticPassword] = password
    }
}

suspend fun Context.readS3ResticPassword(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyS3ResticPassword]?.takeIf { it.isNotEmpty() }
    }.first()
}

suspend fun Context.saveS3ResticInitialized(initialized: Boolean) {
    dataStore.edit { settings ->
        settings[KeyS3ResticInitialized] = initialized
    }
}

suspend fun Context.readS3ResticInitialized(): Boolean {
    return dataStore.data.map { preferences ->
        preferences[KeyS3ResticInitialized] ?: false
    }.first()
}

suspend fun Context.saveS3ResticRepoPath(path: String) {
    dataStore.edit { settings ->
        settings[KeyS3ResticRepoPath] = path
    }
}

suspend fun Context.readS3ResticRepoPath(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyS3ResticRepoPath]
    }.first()
}

// AWS S3 Restic 配置扩展函数
suspend fun Context.saveAwsS3ResticPassword(password: String) {
    dataStore.edit { settings ->
        settings[KeyAwsS3ResticPassword] = password
    }
}

suspend fun Context.readAwsS3ResticPassword(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyAwsS3ResticPassword]?.takeIf { it.isNotEmpty() }
    }.first()
}

suspend fun Context.saveAwsS3ResticInitialized(initialized: Boolean) {
    dataStore.edit { settings ->
        settings[KeyAwsS3ResticInitialized] = initialized
    }
}

suspend fun Context.readAwsS3ResticInitialized(): Boolean {
    return dataStore.data.map { preferences ->
        preferences[KeyAwsS3ResticInitialized] ?: false
    }.first()
}

suspend fun Context.saveAwsS3ResticRepoPath(path: String) {
    dataStore.edit { settings ->
        settings[KeyAwsS3ResticRepoPath] = path
    }
}

suspend fun Context.readAwsS3ResticRepoPath(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyAwsS3ResticRepoPath]
    }.first()
}

// 阿里云 OSS Restic 配置扩展函数
suspend fun Context.saveAliyunOssResticPassword(password: String) {
    dataStore.edit { settings ->
        settings[KeyAliyunOssResticPassword] = password
    }
}

suspend fun Context.readAliyunOssResticPassword(): String? {
    return dataStore.data.map { preferences ->
        // 旧版列可能残留空串（例如曾用空密码初始化新账户），空串不能短路后续的旧本地密码回退。
        preferences[KeyAliyunOssResticPassword]?.takeIf { it.isNotEmpty() }
    }.first()
}

suspend fun Context.saveAliyunOssResticInitialized(initialized: Boolean) {
    dataStore.edit { settings ->
        settings[KeyAliyunOssResticInitialized] = initialized
    }
}

suspend fun Context.readAliyunOssResticInitialized(): Boolean {
    return dataStore.data.map { preferences ->
        preferences[KeyAliyunOssResticInitialized] ?: false
    }.first()
}

suspend fun Context.saveAliyunOssResticRepoPath(path: String) {
    dataStore.edit { settings ->
        settings[KeyAliyunOssResticRepoPath] = path
    }
}

suspend fun Context.readAliyunOssResticRepoPath(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyAliyunOssResticRepoPath]
    }.first()
}

// 华为云 OBS Restic 配置扩展函数
suspend fun Context.saveHuaweiObsResticPassword(password: String) {
    dataStore.edit { settings ->
        settings[KeyHuaweiObsResticPassword] = password
    }
}

suspend fun Context.readHuaweiObsResticPassword(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyHuaweiObsResticPassword]?.takeIf { it.isNotEmpty() }
    }.first()
}

suspend fun Context.saveHuaweiObsResticInitialized(initialized: Boolean) {
    dataStore.edit { settings ->
        settings[KeyHuaweiObsResticInitialized] = initialized
    }
}

suspend fun Context.readHuaweiObsResticInitialized(): Boolean {
    return dataStore.data.map { preferences ->
        preferences[KeyHuaweiObsResticInitialized] ?: false
    }.first()
}

suspend fun Context.saveHuaweiObsResticRepoPath(path: String) {
    dataStore.edit { settings ->
        settings[KeyHuaweiObsResticRepoPath] = path
    }
}

suspend fun Context.readHuaweiObsResticRepoPath(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyHuaweiObsResticRepoPath]
    }.first()
}

// FTP Restic 配置扩展函数
suspend fun Context.saveFtpResticPassword(password: String) {
    dataStore.edit { settings ->
        settings[KeyFtpResticPassword] = password
    }
}

suspend fun Context.readFtpResticPassword(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyFtpResticPassword]?.takeIf { it.isNotEmpty() }
    }.first()
}

suspend fun Context.saveFtpResticInitialized(initialized: Boolean) {
    dataStore.edit { settings ->
        settings[KeyFtpResticInitialized] = initialized
    }
}

suspend fun Context.readFtpResticInitialized(): Boolean {
    return dataStore.data.map { preferences ->
        preferences[KeyFtpResticInitialized] ?: false
    }.first()
}

suspend fun Context.saveFtpResticRepoPath(path: String) {
    dataStore.edit { settings ->
        settings[KeyFtpResticRepoPath] = path
    }
}

suspend fun Context.readFtpResticRepoPath(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyFtpResticRepoPath]
    }.first()
}

// WebDAV Restic 配置扩展函数
suspend fun Context.saveWebdavResticPassword(password: String) {
    dataStore.edit { settings ->
        settings[KeyWebdavResticPassword] = password
    }
}

suspend fun Context.readWebdavResticPassword(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyWebdavResticPassword]?.takeIf { it.isNotEmpty() }
    }.first()
}

suspend fun Context.saveWebdavResticInitialized(initialized: Boolean) {
    dataStore.edit { settings ->
        settings[KeyWebdavResticInitialized] = initialized
    }
}

suspend fun Context.readWebdavResticInitialized(): Boolean {
    return dataStore.data.map { preferences ->
        preferences[KeyWebdavResticInitialized] ?: false
    }.first()
}

suspend fun Context.saveWebdavResticRepoPath(path: String) {
    dataStore.edit { settings ->
        settings[KeyWebdavResticRepoPath] = path
    }
}

suspend fun Context.readWebdavResticRepoPath(): String? {
    return dataStore.data.map { preferences ->
        preferences[KeyWebdavResticRepoPath]
    }.first()
}
