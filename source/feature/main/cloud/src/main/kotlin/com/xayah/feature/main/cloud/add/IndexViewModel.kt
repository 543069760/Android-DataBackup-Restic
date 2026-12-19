package com.xayah.feature.main.cloud.add

import android.content.Context
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import com.xayah.core.common.util.RemotePathUtil
import com.xayah.core.data.repository.CloudRepository
import com.xayah.core.model.CloudType
import com.xayah.core.model.SFTPAuthMode
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.FTPExtra
import com.xayah.core.model.database.SFTPExtra
import com.xayah.core.model.database.WebDAVExtra
import com.xayah.core.model.database.WebDAVProtocol
import com.xayah.core.model.database.S3Extra
import com.xayah.core.model.database.S3Protocol
import com.xayah.core.model.database.AwsS3Extra
import com.xayah.core.model.database.AwsS3Protocol
import com.xayah.core.model.database.AliyunOssExtra
import com.xayah.core.model.database.AliyunOssProtocol
import com.xayah.core.model.database.HuaweiObsExtra
import com.xayah.core.model.database.HuaweiObsProtocol
import com.xayah.core.model.database.SMBExtra
import com.xayah.core.network.client.getCloud
import com.xayah.core.restic.ResticPreflight
import com.xayah.core.ui.material3.SnackbarDuration
import com.xayah.core.ui.material3.SnackbarType
import com.xayah.core.ui.route.MainRoutes
import com.xayah.core.ui.viewmodel.BaseViewModel
import com.xayah.core.ui.viewmodel.IndexUiEffect
import com.xayah.core.ui.viewmodel.UiIntent
import com.xayah.core.ui.viewmodel.UiState
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.toFriendlyMessage
import com.xayah.core.util.decodeURL
import com.xayah.feature.main.cloud.R
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

data class IndexUiState(
    val currentName: String,
    val cloudEntity: CloudEntity?,
    val isProcessing: Boolean,
) : UiState

sealed class IndexUiIntent : UiIntent {
    data object Initialize : IndexUiIntent()

    data class UpdateEntity(
        val name: String,
        val remote: String,
        val type: CloudType,
        val url: String,
        val username: String,
        val password: String,
        val extra: String,
    ) : IndexUiIntent()

    data class CreateAccount(val navController: NavHostController) : IndexUiIntent()

    data object TestConnection : IndexUiIntent()
    data class DeleteAccount(val navController: NavHostController) : IndexUiIntent()
    data class SetRemotePath(val context: Context) : IndexUiIntent()
}

@ExperimentalMaterial3Api
@HiltViewModel
class IndexViewModel @Inject constructor(
    private val cloudRepo: CloudRepository,
    args: SavedStateHandle,
) : BaseViewModel<IndexUiState, IndexUiIntent, IndexUiEffect>(
    IndexUiState(
        currentName = args.get<String>(MainRoutes.ARG_ACCOUNT_NAME)?.decodeURL()?.trim() ?: "",
        cloudEntity = null,
        isProcessing = false,
    )
) {

    suspend fun updateFTPEntity(
        name: String, remote: String, url: String,
        username: String, password: String, port: String,
        resticPassword: String = "",          // 新增：账户级 restic 仓库密码
        resticInitialized: Boolean,
    ) {
        val extra = GsonUtil().toJson(
            FTPExtra(
                port = port.toIntOrNull() ?: 21,
                resticPassword = resticPassword, // 新增
                resticInitialized = resticInitialized,
            )
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.FTP,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    suspend fun updateSMBEntity(
        name: String, remote: String, url: String,
        username: String, password: String, port: String,
        domain: String = "",
        resticPassword: String = "",
        resticInitialized: Boolean,
    ) {
        // share 从 remote 路径第一段自动提取（用户通过远程路径选择器选择 share）
        val share = remote.trim('/').takeWhile { it != '/' }.let { if (it.isEmpty()) "" else it }
        val extra = GsonUtil().toJson(
            SMBExtra(
                port = port.toIntOrNull() ?: 445,
                share = share,
                domain = domain,
                resticPassword = resticPassword,
                resticInitialized = resticInitialized,
            )
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.SMB,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    suspend fun updateSFTPEntity(
        name: String, remote: String, url: String,
        username: String, password: String, port: String,
        mode: SFTPAuthMode, privateKey: String,
        resticPassword: String = "",          // 新增：账户级 restic 仓库密码
        resticInitialized: Boolean,
    ) {
        val extra = GsonUtil().toJson(
            SFTPExtra(
                port = port.toIntOrNull() ?: 22,
                privateKey = privateKey,
                mode = mode,
                resticPassword = resticPassword, // 新增
                resticInitialized = resticInitialized,
            )
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.SFTP,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    private val webdavPortSuffix = Regex("""^(.*):(\d+)$""")

    /**
     * 把 WebDAV 完整 endpoint 拆成「主机（可带路径，不含端口）」与「端口」。
     * 用于编辑已有账户时回填 UI，也避免端口被重复拼进 URL 栏。
     */
    fun splitWebdavEndpoint(raw: String): Pair<String, String?> {
        val clean = raw.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
        val slash = clean.indexOf('/')
        val authority = if (slash >= 0) clean.substring(0, slash) else clean
        val path = if (slash >= 0) clean.substring(slash) else ""
        val portMatch = webdavPortSuffix.find(authority)
        val host = portMatch?.groupValues?.get(1) ?: authority
        return (host + path) to portMatch?.groupValues?.get(2)
    }

    /**
     * 按协议把 UI 的「地址 + 端口」拼成 opendal:webdav 需要的完整 endpoint。
     * 端口必须插在 authority 之后、路径之前（URL 栏允许写 nas.example.com/dav）。
     */
    fun buildWebdavEndpoint(url: String, port: String, protocol: WebDAVProtocol): String {
        val (hostAndPath, _) = splitWebdavEndpoint(url)
        val slash = hostAndPath.indexOf('/')
        val host = if (slash >= 0) hostAndPath.substring(0, slash) else hostAndPath
        val path = if (slash >= 0) hostAndPath.substring(slash) else ""
        val scheme = if (protocol == WebDAVProtocol.HTTPS) "https" else "http"
        val defaultPort = if (protocol == WebDAVProtocol.HTTPS) 443 else 80
        val portValue = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: defaultPort
        return "$scheme://$host:$portValue$path"
    }

    suspend fun updateWebDAVEntity(
        name: String,
        remote: String,
        url: String,
        port: String = "",
        username: String,
        password: String,
        insecure: Boolean,
        protocol: WebDAVProtocol,               // 新增
        resticPassword: String = "",            // 新增
        resticInitialized: Boolean,
    ) {
        val extra = GsonUtil().toJson(
            WebDAVExtra(
                insecure = insecure,
                protocol = protocol,
                resticPassword = resticPassword,
                resticInitialized = resticInitialized,
            )
        )
        // URL 栏只填地址（可带路径），端口由独立字段给出；落库的 host 仍是完整 endpoint。
        val fullUrl = buildWebdavEndpoint(url, port, protocol)
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.WEBDAV,
                url = fullUrl,                  // 最终落 CloudEntity.host
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    // 新增：纯构造，字段映射必须与 onEvent(UpdateEntity) 完全一致
    fun buildS3CloudEntity(
        name: String, remote: String, type: String,
        accessKeyId: String, secretAccessKey: String,
        bucket: String, endpoint: String,
        protocol: S3Protocol,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val extra = GsonUtil().toJson(
            S3Extra(
                type = type, accessKeyId = accessKeyId,
                secretAccessKey = secretAccessKey, bucket = bucket, endpoint = endpoint,
                protocol = protocol, resticPassword = resticPassword,
                resticInitialized = resticInitialized,
            )
        )
        return CloudEntity(
            name = name,
            type = CloudType.S3,
            host = bucket,
            user = accessKeyId,
            pass = secretAccessKey,
            remote = remote,
            extra = extra,
            activated = false,
        )
    }

    suspend fun updateS3Entity(
        name: String, remote: String, type: String,
        accessKeyId: String, secretAccessKey: String,
        bucket: String, endpoint: String,
        protocol: S3Protocol,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val entity = buildS3CloudEntity(
            name = name, remote = remote, type = type,
            accessKeyId = accessKeyId, secretAccessKey = secretAccessKey,
            bucket = bucket, endpoint = endpoint,
            protocol = protocol, resticPassword = resticPassword,
            resticInitialized = resticInitialized,
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.S3,
                url = bucket,
                username = accessKeyId,
                password = secretAccessKey,
                extra = entity.extra,
                remote = remote,
            )
        )
        return entity
    }

    // 纯构造，字段映射必须与 onEvent(UpdateEntity) 完全一致
    fun buildAwsS3CloudEntity(
        name: String, remote: String, type: String,
        accessKeyId: String, secretAccessKey: String,
        bucket: String, region: String, endpoint: String,
        protocol: AwsS3Protocol,
        enableVirtualHostStyle: Boolean,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val extra = GsonUtil().toJson(
            AwsS3Extra(
                type = type, accessKeyId = accessKeyId,
                secretAccessKey = secretAccessKey, bucket = bucket,
                region = region, endpoint = endpoint,
                protocol = protocol,
                enableVirtualHostStyle = enableVirtualHostStyle,
                resticPassword = resticPassword,
                resticInitialized = resticInitialized,
            )
        )
        return CloudEntity(
            name = name,
            type = CloudType.AWSS3,
            host = bucket,
            user = accessKeyId,
            pass = secretAccessKey,
            remote = remote,
            extra = extra,
            activated = false,
        )
    }

    suspend fun updateAwsS3Entity(
        name: String, remote: String, type: String,
        accessKeyId: String, secretAccessKey: String,
        bucket: String, region: String, endpoint: String,
        protocol: AwsS3Protocol,
        enableVirtualHostStyle: Boolean,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val entity = buildAwsS3CloudEntity(
            name = name, remote = remote, type = type,
            accessKeyId = accessKeyId, secretAccessKey = secretAccessKey,
            bucket = bucket, region = region, endpoint = endpoint,
            protocol = protocol,
            enableVirtualHostStyle = enableVirtualHostStyle,
            resticPassword = resticPassword,
            resticInitialized = resticInitialized,
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.AWSS3,
                url = bucket,
                username = accessKeyId,
                password = secretAccessKey,
                extra = entity.extra,
                remote = remote,
            )
        )
        return entity
    }

    // 阿里云 OSS：纯构造，字段映射必须与 updateAliyunOssEntity 完全一致
    fun buildAliyunOssCloudEntity(
        name: String, remote: String, type: String,
        accessKeyId: String, accessKeySecret: String,
        bucket: String, endpoint: String,
        protocol: AliyunOssProtocol,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val extra = GsonUtil().toJson(
            AliyunOssExtra(
                type = type, accessKeyId = accessKeyId,
                accessKeySecret = accessKeySecret, bucket = bucket,
                endpoint = endpoint, protocol = protocol,
                resticPassword = resticPassword,
                resticInitialized = resticInitialized,
            )
        )
        return CloudEntity(
            name = name,
            type = CloudType.ALIYUNOSS,
            host = bucket,
            user = accessKeyId,
            pass = accessKeySecret,
            remote = remote,
            extra = extra,
            activated = false,
        )
    }

    suspend fun updateAliyunOssEntity(
        name: String, remote: String, type: String,
        accessKeyId: String, accessKeySecret: String,
        bucket: String, endpoint: String,
        protocol: AliyunOssProtocol,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val entity = buildAliyunOssCloudEntity(
            name = name, remote = remote, type = type,
            accessKeyId = accessKeyId, accessKeySecret = accessKeySecret,
            bucket = bucket, endpoint = endpoint,
            protocol = protocol, resticPassword = resticPassword,
            resticInitialized = resticInitialized,
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.ALIYUNOSS,
                url = bucket,
                username = accessKeyId,
                password = accessKeySecret,
                extra = entity.extra,
                remote = remote,
            )
        )
        return entity
    }

    // 华为云 OBS：纯构造，字段映射必须与 updateHuaweiObsEntity 完全一致
    fun buildHuaweiObsCloudEntity(
        name: String, remote: String, type: String,
        accessKeyId: String, secretAccessKey: String,
        bucket: String, endpoint: String,
        protocol: HuaweiObsProtocol,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val extra = GsonUtil().toJson(
            HuaweiObsExtra(
                type = type, accessKeyId = accessKeyId,
                secretAccessKey = secretAccessKey, bucket = bucket,
                endpoint = endpoint, protocol = protocol,
                resticPassword = resticPassword,
                resticInitialized = resticInitialized,
            )
        )
        return CloudEntity(
            name = name,
            type = CloudType.HUAWEIOBS,
            host = bucket,
            user = accessKeyId,
            pass = secretAccessKey,
            remote = remote,
            extra = extra,
            activated = false,
        )
    }

    suspend fun updateHuaweiObsEntity(
        name: String, remote: String, type: String,
        accessKeyId: String, secretAccessKey: String,
        bucket: String, endpoint: String,
        protocol: HuaweiObsProtocol,
        resticPassword: String,
        resticInitialized: Boolean,
    ): CloudEntity {
        val entity = buildHuaweiObsCloudEntity(
            name = name, remote = remote, type = type,
            accessKeyId = accessKeyId, secretAccessKey = secretAccessKey,
            bucket = bucket, endpoint = endpoint,
            protocol = protocol, resticPassword = resticPassword,
            resticInitialized = resticInitialized,
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.HUAWEIOBS,
                url = bucket,
                username = accessKeyId,
                password = secretAccessKey,
                extra = entity.extra,
                remote = remote,
            )
        )
        return entity
    }

    override suspend fun onEvent(state: IndexUiState, intent: IndexUiIntent) {
        when (intent) {
            is IndexUiIntent.Initialize -> {
                if (uiState.value.currentName.isNotEmpty()) {
                    emitState(state.copy(cloudEntity = cloudRepo.queryByName(uiState.value.currentName)))
                }
            }

            is IndexUiIntent.CreateAccount -> {
                cloudRepo.upsert(state.cloudEntity!!)
                withMainContext {
                    intent.navController.popBackStack()
                    if (state.currentName.isEmpty()) {
                        intent.navController.popBackStack()
                    }
                }
            }

            is IndexUiIntent.UpdateEntity -> {
                emitState(
                    state.copy(
                        cloudEntity = CloudEntity(
                            name = intent.name,
                            type = intent.type,
                            host = intent.url,
                            user = intent.username,
                            pass = intent.password,
                            // 统一成目录存储形态（以 "/" 结尾）：picker 与手输都已归一化，
                            // 这里再兜一次，保证编辑历史账户直接保存时也会升级为带 "/" 的写法。
                            remote = RemotePathUtil.toStoredDirectoryPath(intent.remote),
                            extra = intent.extra,
                            activated = false,
                        )
                    )
                )
            }

            is IndexUiIntent.TestConnection -> {
                emitState(state.copy(isProcessing = true))
                emitEffect(IndexUiEffect.DismissSnackbar)
                emitEffectOnIO(
                    IndexUiEffect.ShowSnackbar(
                        type = SnackbarType.Loading,
                        message = cloudRepo.getString(R.string.processing),
                        duration = SnackbarDuration.Indefinite,
                    )
                )
                runCatching {
                    // 明确指定 skipRemoteCheck = true,测试连接不需要远程路径
                    val entity = state.cloudEntity!!
                    // 只验连通，但主机字段仍必须是纯主机（不能把路径写进 URL 栏）。
                    ResticPreflight.hostError(cloudRepo.context, entity)?.let { throw IllegalArgumentException(it) }
                    cloudRepo.withClient(entity, skipRemoteCheck = true) { client, _ ->
                        client.testConnection()
                    }
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    val message = if (entity.remote.isEmpty()) {
                        cloudRepo.getString(com.xayah.core.common.R.string.connection_established_no_remote)
                    } else {
                        cloudRepo.getString(R.string.connection_established)
                    }
                    emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Success, message = message))
                }.onFailure {
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    if (it.localizedMessage != null)
                        emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.toFriendlyMessage(cloudRepo.context), duration = SnackbarDuration.Long))
                }
                emitState(state.copy(isProcessing = false))
            }

            is IndexUiIntent.DeleteAccount -> {
                cloudRepo.delete(cloudRepo.queryByName(uiState.value.currentName)!!)
                withMainContext {
                    intent.navController.popBackStack()
                }
            }

            is IndexUiIntent.SetRemotePath -> {
                emitState(uiState.value.copy(isProcessing = true))
                val context = intent.context
                emitEffect(IndexUiEffect.DismissSnackbar)
                emitEffectOnIO(
                    IndexUiEffect.ShowSnackbar(
                        message = cloudRepo.getString(R.string.processing),
                        duration = SnackbarDuration.Indefinite,
                        type = SnackbarType.Loading,
                    )
                )
                runCatching {
                    // 使用新的重载方法,直接传入 CloudEntity,跳过远程路径检查
                    cloudRepo.withClient(uiState.value.cloudEntity!!, skipRemoteCheck = true) { client, entity ->
                        client.setRemote(context) { remote, extraString ->
                            emitState(uiState.value.copy(cloudEntity = entity.copy(remote = remote, extra = extraString)))
                            emitEffect(IndexUiEffect.DismissSnackbar)
                        }
                    }
                }.onFailure {
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    if (it.localizedMessage != null)
                        emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.toFriendlyMessage(cloudRepo.context), duration = SnackbarDuration.Long))
                }
                emitState(uiState.value.copy(isProcessing = false))
            }
        }
    }
}
