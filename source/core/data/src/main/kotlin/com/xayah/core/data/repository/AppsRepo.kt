package com.xayah.core.data.repository

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.UserHandle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import com.xayah.core.data.R
import com.xayah.core.data.util.srcDir
import com.xayah.core.database.dao.PackageDao
import com.xayah.core.datastore.di.DbDispatchers.Default
import com.xayah.core.datastore.di.Dispatcher
import com.xayah.core.datastore.InstalledAppsSnapshotStore
import com.xayah.core.datastore.readCustomSUFile
import com.xayah.core.datastore.readLoadSystemApps
import com.xayah.core.datastore.readLoadedIconMD5
import com.xayah.core.datastore.saveLoadedIconMD5
import com.xayah.core.hiddenapi.castTo
import com.xayah.core.model.App
import com.xayah.core.model.CompressionType
import com.xayah.core.model.DataState
import com.xayah.core.model.DataType
import com.xayah.core.model.DefaultPreserveId
import com.xayah.core.model.OpType
import com.xayah.core.model.SettingsData
import com.xayah.core.model.UserInfo
import com.xayah.core.model.database.LabelAppCrossRefEntity
import com.xayah.core.model.database.PackageDataStates
import com.xayah.core.model.database.PackageDataStatesEntity
import com.xayah.core.model.database.PackageDataStats
import com.xayah.core.model.database.PackageEntity
import com.xayah.core.model.database.PackageExtraInfo
import com.xayah.core.model.database.PackageIndexInfo
import com.xayah.core.model.database.PackageInfo
import com.xayah.core.model.database.PackageStorageStats
import com.xayah.core.model.database.PackageUpdateEntity
import com.xayah.core.model.database.asExternalModel
import com.xayah.core.rootservice.parcelables.InstalledAppEntry
import com.xayah.core.rootservice.parcelables.InstalledAppsMode
import com.xayah.core.rootservice.parcelables.InstalledAppsSnapshot
import com.xayah.core.rootservice.parcelables.InstalledAppsSnapshotCodec
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.rootservice.util.DataDirResolver
import com.xayah.core.util.ConfigsPackageRestoreName
import com.xayah.core.util.DateUtil
import com.xayah.core.util.IconRelativeDir
import com.xayah.core.util.PathUtil
import com.xayah.core.util.command.BaseUtil
import com.xayah.core.util.command.PackageUtil
import com.xayah.core.util.command.Tar
import com.xayah.core.util.filesDir
import com.xayah.core.util.iconDir
import com.xayah.core.util.localBackupSaveDir
import com.xayah.core.util.withLog
import com.xayah.core.util.withMainContext
import com.xayah.core.util.LogUtil
import com.xayah.core.network.client.S3ClientImpl
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import javax.inject.Inject

class AppsRepo @Inject constructor(
    @ApplicationContext private val context: Context,
    @Dispatcher(Default) private val defaultDispatcher: CoroutineDispatcher,
    private val appsDao: PackageDao,
    private val packageRepo: PackageRepository,
    private val rootService: RemoteRootService,
    private val settingsDataRepo: SettingsDataRepo,
    private val pathUtil: PathUtil,
    private val cloudRepo: CloudRepository
) {
    fun getBackups(filters: Flow<Filters>): Flow<Set<String>> = combine(
        filters,
        appsDao.queryPackagesFlow(opType = OpType.RESTORE).flowOn(defaultDispatcher),
    ) { f, p ->
        p.filter { it.indexInfo.cloud == f.cloud && it.indexInfo.backupDir == f.backupDir }
            .map { it.pkgUserKey }.toSet()
    }

    fun getInstalledApps(users: Flow<List<UserInfo>>): Flow<Set<String>> = users.map { u ->
        val set = mutableSetOf<String>()
        u.forEach {
            set.addAll(
                rootService.getInstalledPackagesAsUser(0, it.id)
                    .map { p -> "${p.packageName}-${it.id}" }.toSet()
            )
        }
        set
    }

    fun getApp(id: Long) = appsDao.queryPackageFlow(id).flowOn(defaultDispatcher)

    fun getApps(
        opType: OpType,
        listData: Flow<ListData>,
        pkgUserSet: Flow<Set<String>>,
        refs: Flow<List<LabelAppCrossRefEntity>>,
        labels: Flow<Set<String>>,
        cloudName: String,
        backupDir: String
    ): Flow<List<App>> = combine(
        listData, pkgUserSet, refs, labels, when (opType) {
            OpType.BACKUP -> appsDao.queryPackagesFlow(opType = opType)
            OpType.RESTORE -> appsDao.queryPackagesFlow(
                opType = opType, cloud = cloudName, backupDir = backupDir
            )
        }
    ) { lData, pSet, lRefs, lLabels, apps ->
        val data = lData.castTo<ListData.Apps>()
        // 标签过滤原实现是「每个 item 线性扫一遍 refs」，5000 项 × N 标签是 O(n·m)；
        // 先摊平成 Set 再判存在，整体降到 O(n + m)。
        val labelKeys = if (lLabels.isEmpty()) null else lRefs.mapTo(HashSet(lRefs.size)) { ref ->
            Triple(ref.packageName, ref.userId, ref.preserveId)
        }
        // 原实现先 sortedWith(排序规则) 再 sortedByDescending(已激活/已屏蔽)，
        // 等于对整表排两遍；合并成一个比较器后只排一遍。
        val pinnedFirst = Comparator<PackageEntity> { p1, p2 ->
            val a = p1.extraInfo.activated || p1.extraInfo.blocked
            val b = p2.extraInfo.activated || p2.extraInfo.blocked
            when {
                a == b -> 0
                a -> -1
                else -> 1
            }
        }
        val comparator = pinnedFirst.then(
            packageRepo.getSortComparatorNew(sortIndex = data.sortIndex, sortType = data.sortType)
        )
        apps.asSequence().filter(packageRepo.getKeyPredicateNew(key = data.searchQuery))
            .filter(packageRepo.getShowSystemAppsPredicate(value = data.filters.showSystemApps))
            .filter(
                packageRepo.getHasBackupsPredicate(
                    value = data.filters.hasBackups, pkgUserSet = pSet
                )
            ).filter(
                packageRepo.getHasNoBackupsPredicate(
                    value = data.filters.hasNoBackups, pkgUserSet = pSet
                )
            ).filter(
                packageRepo.getInstalledPredicate(
                    value = data.filters.installedApps, pkgUserSet = pSet
                )
            ).filter(
                packageRepo.getNotInstalledPredicate(
                    value = data.filters.notInstalledApps, pkgUserSet = pSet
                )
            )
            .filter(packageRepo.getUserIdPredicateNew(userId = data.userList.getOrNull(data.userIndex)?.id))
            .filter { p ->
                labelKeys == null || Triple(p.packageName, p.userId, p.preserveId) in labelKeys
            }
            .sortedWith(comparator).toList()
            .map(PackageEntity::asExternalModel)
    }.flowOn(defaultDispatcher)

    fun countApps(opType: OpType) = appsDao.countPackagesFlow(opType = opType, blocked = false)
    fun countSelectedApps(opType: OpType) =
        appsDao.countActivatedPackagesFlow(opType = opType, blocked = false)

    suspend fun getLoadSystemApps() = context.readLoadSystemApps().first()

    suspend fun selectApp(id: Long, selected: Boolean) {
        appsDao.activateById(id, selected)
    }

    suspend fun selectDataItems(
        id: Long,
        apk: DataState,
        user: DataState,
        userDe: DataState,
        data: DataState,
        obb: DataState,
        media: DataState
    ) {
        appsDao.selectDataItemsById(
            id, apk.name, user.name, userDe.name, data.name, obb.name, media.name
        )
    }

    suspend fun selectAll(ids: List<Long>) {
        appsDao.activateByIds(ids, true)
    }

    suspend fun unselectAll(ids: List<Long>) {
        appsDao.activateByIds(ids, false)
    }

    suspend fun reverseAll(ids: List<Long>) {
        appsDao.reverseActivatedByIds(ids)
    }

    suspend fun blockSelected(ids: List<Long>) {
        appsDao.blockByIds(ids)
    }

    suspend fun blockByIds(ids: List<Long>) {
        appsDao.blockByIds(ids)
    }

    /** 设置/解除拉黑；复用 PackageRepository.setBlocked，与黑名单设置页行为一致 */
    suspend fun setBlocked(id: Long, blocked: Boolean) {
        packageRepo.setBlocked(id, blocked)
    }
    suspend fun setEnabled(id: Long, enabled: Boolean) {
        appsDao.setEnabled(id, enabled)
    }

    suspend fun deleteSelected(ids: List<Long>) {
        val appsDir = pathUtil.getLocalBackupAppsDir()
        val deletedIds = mutableListOf<Long>()
        ids.forEach {
            val app = appsDao.queryById(it)
            if (app != null) {
                val isSuccess = if (app.indexInfo.cloud.isEmpty()) {
                    val src = "${appsDir}/${app.archivesRelativeDir}"
                    rootService.deleteRecursively(src)
                } else {
                    runCatching {
                        cloudRepo.withClient(app.indexInfo.cloud) { client, entity ->
                            val remote = entity.remoteKey
                            val remoteArchivesPackagesDir = pathUtil.getCloudRemoteAppsDir(remote)
                            val src = "${remoteArchivesPackagesDir}/${app.archivesRelativeDir}"
                            if (client.exists(src)) client.deleteRecursively(src)
                        }
                    }.withLog().isSuccess
                }
                if (isSuccess) deletedIds.add(app.id)
            }
        }
        appsDao.deleteByIds(deletedIds)
    }

    suspend fun setDataItems(ids: List<Long>, selections: PackageDataStates) {
        appsDao.updatePackageDataStates(ids.map { PackageDataStatesEntity(it, selections) })
    }

    /**
     * A+B 主入口：一次 AIDL 往返取回所有用户的精简快照，按 FULL / DELTA / UNCHANGED 落库。
     *
     * 返回 false 表示新链路不可用（binder 异常、老版本 root 进程、采集结果为空），
     * 调用方必须回退到 [fullInitialize] / [fastInitialize]，保证列表不会停在旧数据。
     */
    suspend fun syncInstalledApps(
        forceFull: Boolean,
        onInit: suspend (cur: Int, max: Int, content: String) -> Unit,
    ): Boolean {
        val store = InstalledAppsSnapshotStore(context)
        val loadSystemApps = context.readLoadSystemApps().first()
        // 「显示系统应用」偏好变化不会改 packages.xml，必须显式让基线失效；
        // 上次是部分可见组合同理，两种情况都强制走 FULL 重算过滤结果。
        val preferenceChanged = store.lastLoadSystemApps() != loadSystemApps
        val knownDigest = if (store.isPartial() || preferenceChanged) "" else store.digest()
        val snapshot = try {
            rootService.getInstalledAppsSnapshot(knownDigest, forceFull, InstalledAppsSnapshotCodec.SCHEMA)
        } catch (t: Throwable) {
            LogUtil.log { "AppsRepo" to "Installed apps snapshot unavailable: ${t.message}" }
            null
        }
        if (snapshot == null) {
            LogUtil.log { "AppsRepo" to "Installed apps snapshot=null, fallback to legacy" }
            return false
        }

        LogUtil.log {
            "AppsRepo" to "[app] mode=${snapshot.mode} known=${knownDigest.take(8)} " +
                    "server=${snapshot.serverDigest.take(8)} partial=${snapshot.partial} " +
                    "force=$forceFull prefChanged=$preferenceChanged " +
                    "added=${snapshot.added.size} changed=${snapshot.changed.size} removed=${snapshot.removed.size}"
        }

        when (snapshot.mode) {
            InstalledAppsMode.UNCHANGED -> {
                saveSnapshotState(store, snapshot, loadSystemApps)
                return true
            }

            InstalledAppsMode.FULL -> {
                // 空 FULL 视为 PM 采集失败：绝不能据此清空 Room。
                if (snapshot.added.isEmpty()) {
                    LogUtil.log { "AppsRepo" to "[app] empty FULL, fallback to legacy (Room untouched)" }
                    return false
                }
                applyFullSnapshot(snapshot, onInit)
            }

            InstalledAppsMode.DELTA -> applyDeltaSnapshot(snapshot, onInit)
        }
        saveSnapshotState(store, snapshot, loadSystemApps)
        return true
    }

    private fun saveSnapshotState(
        store: InstalledAppsSnapshotStore,
        snapshot: InstalledAppsSnapshot,
        loadSystemApps: Boolean,
    ) {
        val unlockedCsv = snapshot.users.joinToString(",") { "${it.id}:${it.unlocked}" }
        // partial 不落基线：下次启动必然走 FULL 重算（FBE 自愈）。
        store.save(
            digest = if (snapshot.partial) "" else snapshot.serverDigest,
            partial = snapshot.partial,
            unlockedCsv = unlockedCsv,
            loadSystemApps = loadSystemApps,
        )
    }

    private suspend fun applyFullSnapshot(
        snapshot: InstalledAppsSnapshot,
        onInit: suspend (cur: Int, max: Int, content: String) -> Unit,
    ) {
        val loadSystemApps = context.readLoadSystemApps().first()
        val entries = snapshot.added.filter {
            loadSystemApps || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0
        }
        val byUser = entries.groupBy { it.userId }

        // partial（有用户未解锁 / /data/system 不可读）时可见集合不完整，
        // 此时禁止删除任何存量记录，只做 upsert，否则 CE 应用会被误判为「已卸载」。
        if (!snapshot.partial) {
            // 只清理「本次确实采集到包」的用户；未出现在快照里的用户保持原样，
            // 避免把 PM 未覆盖到的用户误判为整个用户的应用都被卸载。
            for (userId in byUser.keys) {
                val installed = byUser[userId].orEmpty().map { it.packageName }
                // 「不显示系统应用」只是过滤展示，不能把它们当成已卸载删掉。
                val filteredSystemApps = if (loadSystemApps) emptyList() else snapshot.added
                    .filter { it.userId == userId && (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 }
                    .map { it.packageName }
                val candidates = (installed + filteredSystemApps).toSet()
                val outdated = appsDao.queryPkgSetByUserId(OpType.BACKUP, userId).toSet().subtract(candidates)
                if (outdated.isNotEmpty()) appsDao.deleteByPkgNames(OpType.BACKUP, userId, outdated)
            }
        }

        applyEntries(entries, onInit)
    }

    private suspend fun applyDeltaSnapshot(
        snapshot: InstalledAppsSnapshot,
        onInit: suspend (cur: Int, max: Int, content: String) -> Unit,
    ) {
        val loadSystemApps = context.readLoadSystemApps().first()
        snapshot.removed.groupBy { it.userId }.forEach { (userId, keys) ->
            appsDao.deleteByPkgNames(OpType.BACKUP, userId, keys.map { it.packageName }.toSet())
        }
        val entries = (snapshot.added + snapshot.changed).filter {
            loadSystemApps || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0
        }
        if (entries.isNotEmpty()) applyEntries(entries, onInit)
    }

    private suspend fun applyEntries(
        entries: List<InstalledAppEntry>,
        onInit: suspend (cur: Int, max: Int, content: String) -> Unit,
    ) {
        val pm = context.packageManager
        val existing = mutableMapOf<String, PackageEntity>()
        for (userId in entries.map { it.userId }.distinct()) {
            appsDao.queryPkgEntitiesByUserId(OpType.BACKUP, userId).forEach {
                existing["$userId/${it.packageName}"] = it
            }
        }
        val toInsert = mutableListOf<PackageEntity>()
        val toUpdate = mutableListOf<PackageEntity>()
        entries.forEachIndexed { index, entry ->
            onInit(index, entries.size, entry.packageName)
            val old = existing["${entry.userId}/${entry.packageName}"]
            if (old == null) {
                toInsert.add(newAppEntity(entry, pm))
            } else if (applyEntryToEntity(old, entry, pm)) {
                toUpdate.add(old)
            }
        }
        if (toInsert.isNotEmpty()) appsDao.upsert(toInsert)
        // 只有真正变化的包才置 firstUpdated=false，避免 FULL 让 fastUpdate 退化为全量采集。
        toUpdate.forEach { appsDao.update(it) }
    }

    private fun newAppEntity(e: InstalledAppEntry, pm: PackageManager): PackageEntity = PackageEntity(
        id = 0,
        indexInfo = PackageIndexInfo(
            opType = OpType.BACKUP,
            packageName = e.packageName,
            userId = e.userId,
            compressionType = CompressionType.TAR,
            preserveId = DefaultPreserveId,
            cloud = "",
            backupDir = "",
            backupTimestamp = 0L,
        ),
        packageInfo = PackageInfo(
            label = resolveLabel(e.packageName, pm),
            versionName = e.versionName,
            versionCode = e.versionCode,
            flags = e.flags,
            firstInstallTime = e.firstInstallTime,
            lastUpdateTime = e.lastUpdateTime,
        ),
        extraInfo = PackageExtraInfo(
            uid = e.uid,
            hasKeystore = false,
            permissions = listOf(),
            ssaid = "",
            lastBackupTime = 0L,
            blocked = false,
            activated = false,
            firstUpdated = false,
            enabled = e.enabled,
        ),
        dataStates = PackageDataStates(),
        storageStats = PackageStorageStats(),
        dataStats = PackageDataStats(),
        displayStats = PackageDataStats(),
    )

    /** @return 是否确有字段变化；false 表示既不写库、也不触发 fastUpdate 重采富字段。 */
    private fun applyEntryToEntity(entity: PackageEntity, e: InstalledAppEntry, pm: PackageManager): Boolean {
        val info = entity.packageInfo
        val extra = entity.extraInfo
        val changed = info.versionName != e.versionName || info.versionCode != e.versionCode ||
                info.flags != e.flags || info.firstInstallTime != e.firstInstallTime ||
                info.lastUpdateTime != e.lastUpdateTime || extra.uid != e.uid || extra.enabled != e.enabled
        if (!changed) return false
        info.label = resolveLabel(e.packageName, pm)
        info.versionName = e.versionName
        info.versionCode = e.versionCode
        info.flags = e.flags
        info.firstInstallTime = e.firstInstallTime
        info.lastUpdateTime = e.lastUpdateTime
        extra.uid = e.uid
        extra.enabled = e.enabled
        extra.firstUpdated = false
        return true
    }

    /** label 在 app 侧解析，避免 root 的 systemContext 与 app 的语言/区域配置不一致。 */
    private fun resolveLabel(packageName: String, pm: PackageManager): String = try {
        pm.getApplicationInfo(packageName, 0).loadLabel(pm).toString()
    } catch (t: Throwable) {
        packageName
    }

    /**
     * Initialize only newly installed apps or remove uninstalled apps.
     *
     * Faster than [fastInitialize] if there are too many newly installed apps.
     */
    suspend fun fullInitialize(onInit: suspend (cur: Int, max: Int, content: String) -> Unit) {
        val loadSystemApps = context.readLoadSystemApps().first()
        val settings = settingsDataRepo.settingsData.first()
        val pm = context.packageManager
        val userInfoList = rootService.getUsers()
        for (userInfo in userInfoList) {
            val userId = userInfo.id
            val installedPackages = getInstalledPackages(userId)
            val storedSet = appsDao.queryPkgSetByUserId(OpType.BACKUP, userId).toSet()

            // Remove uninstalled apps
            val outdatedPackages =
                storedSet.subtract(installedPackages.map { it.packageName }.toSet())
            appsDao.deleteByPkgNames(
                opType = OpType.BACKUP, userId = userId, packageNames = outdatedPackages
            )

            val apps = mutableListOf<PackageEntity>()
            installedPackages.forEachIndexed { index, info ->
                onInit(index, installedPackages.size, info.packageName)
                if (storedSet.contains(info.packageName).not()) {
                    val isSystemApp =
                        ((info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
                    if (loadSystemApps || isSystemApp.not()) {
                        apps.add(initializeApp(settings, pm, userId, info))
                    }
                }
            }
            appsDao.upsert(apps)
        }
    }

    /**
     * Initialize only newly installed apps or remove uninstalled apps.
     */
    suspend fun fastInitialize(onInit: suspend (cur: Int, max: Int, content: String) -> Unit) {
        val loadSystemApps = context.readLoadSystemApps().first()
        val settings = settingsDataRepo.settingsData.first()
        val pm = context.packageManager
        val userInfoList = rootService.getUsers()
        for (userInfo in userInfoList) {
            val userId = userInfo.id
            val installedPackages = getInstalledPackages(userId).map { it.packageName }.toSet()
            val storedSet = appsDao.queryPkgSetByUserId(OpType.BACKUP, userId).toSet()

            // Remove uninstalled apps
            val outdatedPackages = storedSet.subtract(installedPackages)
            appsDao.deleteByPkgNames(
                opType = OpType.BACKUP, userId = userId, packageNames = outdatedPackages
            )

            // Add newly install apps
            val apps = mutableListOf<PackageEntity>()
            val missingPackages = installedPackages.subtract(storedSet)
            missingPackages.forEachIndexed { index, pkg ->
                onInit(index, missingPackages.size, pkg)
                val info = rootService.getPackageInfoAsUser(pkg, 0, userId)
                if (info != null) {
                    val isSystemApp =
                        ((info.applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
                    if (loadSystemApps || isSystemApp.not()) {
                        apps.add(initializeApp(settings, pm, userId, info))
                    }
                }
            }
            appsDao.upsert(apps)
        }
    }

    private fun initializeApp(
        settings: SettingsData,
        pm: PackageManager,
        userId: Int,
        info: android.content.pm.PackageInfo
    ): PackageEntity {
        return PackageEntity(
            id = 0,
            indexInfo = PackageIndexInfo(
                opType = OpType.BACKUP,
                packageName = info.packageName,
                userId = userId,
                compressionType = CompressionType.TAR,
                preserveId = DefaultPreserveId,
                cloud = "",
                backupDir = "",
                backupTimestamp = 0L,
            ),
            packageInfo = PackageInfo(
                info.applicationInfo?.loadLabel(pm).toString(),
                versionName = info.versionName ?: "",
                versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    info.versionCode.toLong()
                },
                flags = info.applicationInfo?.flags ?: 0,
                firstInstallTime = info.firstInstallTime,
                lastUpdateTime = info.lastUpdateTime,
            ),
            extraInfo = PackageExtraInfo(
                uid = info.applicationInfo?.uid ?: -1,
                hasKeystore = false,
                permissions = listOf(),
                ssaid = "",
                lastBackupTime = 0L,
                blocked = false,
                activated = false,
                firstUpdated = false,
                enabled = true,
            ),
            dataStates = PackageDataStates(),
            storageStats = PackageStorageStats(),
            dataStats = PackageDataStats(),
            displayStats = PackageDataStats(),
        )
    }

    suspend fun fullUpdate(onUpdate: suspend (cur: Int, max: Int, content: String) -> Unit) {
        val pm = context.packageManager
        val userInfoList = rootService.getUsers()
        BaseUtil.mkdirs(context.iconDir())
        for (userInfo in userInfoList) {
            val userId = userInfo.id
            val userHandle = rootService.getUserHandle(userId)
            val apps = appsDao.queryPkgEntitiesByUserId(OpType.BACKUP, userId)
            val updateList = mutableListOf<PackageUpdateEntity>()

            apps.forEachIndexed { index, pkg ->
                onUpdate(index, apps.size, pkg.packageName)
                val updateEntity = updateApp(pm, pkg, userId, userHandle)
                if (updateEntity != null) {
                    updateList.add(updateEntity)
                }
            }
            appsDao.update(updateList)
        }
    }

    suspend fun fastUpdate(onUpdate: suspend (cur: Int, max: Int, content: String) -> Unit) {
        val pm = context.packageManager
        val apps = appsDao.queryFirstUpdatedApps(opType = OpType.BACKUP, firstUpdated = false)
        val updateList = mutableListOf<PackageUpdateEntity>()
        BaseUtil.mkdirs(context.iconDir())
        apps.forEachIndexed { index, pkg ->
            onUpdate(index, apps.size, pkg.packageName)
            val userId = pkg.userId
            val userHandle = rootService.getUserHandle(userId)
            val updateEntity = updateApp(pm, pkg, userId, userHandle)
            if (updateEntity != null) {
                updateList.add(updateEntity)
            }
        }
        appsDao.update(updateList)
    }

    suspend fun updateApp(pkg: PackageEntity, userId: Int) {
        val pm = context.packageManager
        val userHandle = rootService.getUserHandle(userId)
        val updateEntity = updateApp(pm, pkg, userId, userHandle)
        if (updateEntity != null) {
            appsDao.update(updateEntity)
        }
    }

    private suspend fun updateApp(
        pm: PackageManager, pkg: PackageEntity, userId: Int, userHandle: UserHandle?
    ): PackageUpdateEntity? {
        val info = rootService.getPackageInfoAsUser(
            pkg.packageName, PackageManager.GET_PERMISSIONS, userId
        )
        val updateEntity =
            PackageUpdateEntity(pkg.id, pkg.packageInfo, pkg.extraInfo, pkg.storageStats)
        if (info != null) {
            runCatching {
                val iconPath: String
                val icon: Drawable?
                val iconDrawable =
                    runCatching { context.packageManager.getApplicationIcon(pkg.packageName) }.getOrElse {
                        AppCompatResources.getDrawable(
                            context, android.R.drawable.sym_def_app_icon
                        )
                    }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && iconDrawable is AdaptiveIconDrawable) {
                    iconPath = pathUtil.getPackageIconPath(info.packageName, true)
                    icon = LayerDrawable(arrayOf(iconDrawable.background, iconDrawable.foreground))
                } else {
                    iconPath = pathUtil.getPackageIconPath(info.packageName, false)
                    icon = iconDrawable
                }
                if (icon != null) {
                    BaseUtil.writeIcon(icon = icon, dst = iconPath)
                }
            }.withLog()

            updateEntity.packageInfo.label = info.applicationInfo?.loadLabel(pm).toString()
            updateEntity.packageInfo.versionName = info.versionName ?: ""
            updateEntity.packageInfo.versionCode =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.longVersionCode
                } else {
                    info.versionCode.toLong()
                }
            updateEntity.packageInfo.flags = info.applicationInfo?.flags ?: 0
            updateEntity.packageInfo.firstInstallTime = info.firstInstallTime
            updateEntity.packageInfo.lastUpdateTime = info.lastUpdateTime

            updateEntity.extraInfo.firstUpdated = true
            val uid = info.applicationInfo?.uid ?: -1
            updateEntity.extraInfo.uid = uid
            updateEntity.extraInfo.permissions = rootService.getPermissions(packageInfo = info)
            updateEntity.extraInfo.hasKeystore = false
            updateEntity.extraInfo.ssaid = rootService.getPackageSsaidAsUser(
                packageName = info.packageName, uid = uid, userId = userId
            )
            updateEntity.extraInfo.enabled = info.applicationInfo?.enabled ?: false

            if (userHandle != null) {
                rootService.queryStatsForPackage(info, userHandle).also { stats ->
                    if (stats != null) {
                        updateEntity.storageStats.appBytes = stats.appBytes
                        updateEntity.storageStats.cacheBytes = stats.cacheBytes
                        updateEntity.storageStats.dataBytes = stats.dataBytes
                        updateEntity.storageStats.externalCacheBytes = stats.externalCacheBytes
                    }
                }
            }
            return updateEntity
        } else {
            appsDao.delete(updateEntity.id)
            return null
        }
    }

    private suspend fun getInstalledPackages(userId: Int) =
        rootService.getInstalledPackagesAsUser(0, userId).filter {
            // Filter itself
            it.packageName != context.packageName
        }

    suspend fun load(
        cloudName: String?, onLoad: suspend (cur: Int, max: Int, content: String) -> Unit
    ) {
        if (cloudName.isNullOrEmpty().not()) {
            cloudName?.apply {
                loadCloudIcons(this)
                loadCloudApps(this, onLoad)
            }
        } else {
            loadLocalIcons()
            loadLocalApps(onLoad)
        }
    }

    private suspend fun loadLocalIcons() {
        val archivePath =
            "${pathUtil.getLocalBackupConfigsDir()}/$IconRelativeDir.${CompressionType.TAR.suffix}"
        if (rootService.exists(archivePath)) {
            val loadedIconMD5 = context.readLoadedIconMD5().first()
            val iconMD5 = rootService.calculateMD5(archivePath) ?: ""
            if (loadedIconMD5 != iconMD5) {
                Tar.decompress(
                    cacheDir = context.cacheDir.path,
                    callTar = { stdOut, stdErr, argv -> rootService.callTarCli(stdOut, stdErr, argv) },
                    src = archivePath,
                    dst = context.filesDir(),
                )
                PathUtil.setFilesDirSELinux(context)
                context.saveLoadedIconMD5(iconMD5)
            }
        }
    }

    private suspend fun loadCloudIcons(cloudName: String) = runCatching {
        cloudRepo.withClient(cloudName) { client, entity ->
            val archivePath =
                "${pathUtil.getCloudRemoteConfigsDir(entity.remoteKey)}/$IconRelativeDir.${CompressionType.TAR.suffix}"
            if (client.exists(archivePath)) {
                val tmpDir = pathUtil.getCloudTmpDir()
                cloudRepo.download(client = client, src = archivePath, dstDir = tmpDir) { path ->
                    val loadedIconMD5 = context.readLoadedIconMD5().first()
                    val iconMD5 = rootService.calculateMD5(path) ?: ""
                    if (loadedIconMD5 != iconMD5) {
                        Tar.decompress(
                            cacheDir = context.cacheDir.path,
                            callTar = { stdOut, stdErr, argv ->
                                rootService.callTarCli(
                                    stdOut,
                                    stdErr,
                                    argv
                                )
                            },
                            src = path,
                            dst = context.filesDir(),
                        )
                    }
                }
            }
        }
    }.withLog()

    private fun parseTimestampAndUserId(pathParcelable: PathParcelable): Pair<Long, Int>? {
        runCatching {
            val userPath = pathParcelable.pathList[pathParcelable.pathList.size - 2]
            if (userPath.contains("@")) {
                val parts = userPath.split("@")
                val timestamp = parts.lastOrNull()?.toLongOrNull() ?: 0L
                val userId = parts.first().split("_").lastOrNull()?.toIntOrNull() ?: 0
                return timestamp to userId
            } else {
                // 旧格式,无时间戳
                val userId = userPath.split("_").lastOrNull()?.toIntOrNull() ?: 0
                return 0L to userId
            }
        }
        return null
    }

    private suspend fun loadLocalApps(onLoad: suspend (cur: Int, max: Int, content: String) -> Unit) {
        val path = pathUtil.getLocalBackupAppsDir()
        val paths = rootService.walkFileTree(path)
        paths.forEachIndexed { index, pathParcelable ->
            val fileName = PathUtil.getFileName(pathParcelable.pathString)
            onLoad(index, paths.size, fileName)
            if (fileName == ConfigsPackageRestoreName) {
                runCatching {
                    rootService.readJson<PackageEntity>(pathParcelable.pathString)?.also { p ->
                        p.id = 0
                        p.extraInfo.activated = false
                        p.indexInfo.cloud = ""
                        p.indexInfo.backupDir = context.localBackupSaveDir()
                        parseTimestampAndUserId(pathParcelable)?.also { (timestamp, uId) ->
                            p.indexInfo.backupTimestamp = timestamp
                            p.indexInfo.userId = uId
                            if (timestamp > 0L) {
                                p.indexInfo.preserveId = 0L
                            }
                        }
                    }?.apply {
                        if (appsDao.query(
                                packageName,
                                indexInfo.opType,
                                userId,
                                indexInfo.compressionType,
                                indexInfo.cloud,
                                indexInfo.backupDir,
                                indexInfo.backupTimestamp
                            ) == null
                        ) {
                            appsDao.upsert(this)
                        }
                    }
                }
            }
        }
        rootService.clearEmptyDirectoriesRecursively(path)
        appsDao.queryPackages(OpType.RESTORE, "", context.localBackupSaveDir()).forEach {
            val src = "${path}/${it.archivesRelativeDir}"
            if (rootService.exists(src).not()) {
                appsDao.delete(it.id)
            }
        }
    }

    private suspend fun loadCloudApps(
        cloudName: String,
        onLoad: suspend (cur: Int, max: Int, content: String) -> Unit
    ) = runCatching {
        cloudRepo.withClient(cloudName) { client, entity ->
            val remote = entity.remoteKey
            val path = pathUtil.getCloudRemoteAppsDir(remote)
            if (client.exists(path)) {
                val paths = client.walkFileTree(path)
                val tmpDir = pathUtil.getCloudTmpDir()
                paths.forEachIndexed { index, pathParcelable ->
                    val fileName = PathUtil.getFileName(pathParcelable.pathString)
                    onLoad(index, paths.size, fileName)
                    if (fileName == ConfigsPackageRestoreName) {
                        runCatching {
                            cloudRepo.download(
                                client = client,
                                src = pathParcelable.pathString,
                                dstDir = tmpDir
                            ) { path ->
                                rootService.readJson<PackageEntity>(path)?.apply {
                                    id = 0
                                    extraInfo.activated = false
                                    indexInfo.cloud = entity.name
                                    indexInfo.backupDir = remote

                                    // 解析时间戳和用户ID
                                    parseTimestampAndUserId(pathParcelable)?.also { (timestamp, uId) ->
                                        indexInfo.backupTimestamp = timestamp
                                        indexInfo.userId = uId
                                        if (timestamp > 0L) {
                                            indexInfo.preserveId = 0L
                                        }
                                    }

                                    // 查询数据库,如果不存在则插入
                                    if (appsDao.query(
                                            packageName,
                                            indexInfo.opType,
                                            userId,
                                            indexInfo.compressionType,
                                            indexInfo.cloud,
                                            indexInfo.backupDir,
                                            indexInfo.backupTimestamp
                                        ) == null
                                    ) {
                                        appsDao.upsert(this)
                                    }
                                }
                            }
                        }
                    }
                }

                // 清理不存在的备份记录
                appsDao.queryPackages(OpType.RESTORE, entity.name, entity.remoteKey).forEach {
                    val src = "${path}/${it.archivesRelativeDir}"
                    if (client.exists(src).not()) {
                        appsDao.delete(it.id)
                    }
                }
            }
        }
    }.withLog()

    suspend fun calculateLocalAppSize(app: PackageEntity) {
        app.displayStats.apkBytes = calculateLocalAppDataSize(app, DataType.PACKAGE_APK)
        app.displayStats.userBytes = calculateLocalAppDataSize(app, DataType.PACKAGE_USER)
        app.displayStats.userDeBytes = calculateLocalAppDataSize(app, DataType.PACKAGE_USER_DE)
        app.displayStats.dataBytes = calculateLocalAppDataSize(app, DataType.PACKAGE_DATA)
        app.displayStats.obbBytes = calculateLocalAppDataSize(app, DataType.PACKAGE_OBB)
        app.displayStats.mediaBytes = calculateLocalAppDataSize(app, DataType.PACKAGE_MEDIA)
        appsDao.upsert(app)
    }

    private suspend fun calculateLocalAppDataSize(p: PackageEntity, dataType: DataType): Long {
        val src = getLocalAppDataSrcDir(p, dataType)
        if (!rootService.exists(src)) return 0
        // 走 calculateSizeOrNull 而不是 calculateSize：超时/异常时这里是「未知」而非「空目录」。
        // 详情页把未知按 0 展示会和真实的空目录混淆，且会把 0 写进 DB 覆盖掉上一次的有效值，
        // 所以宁可保留上一次的数值不动。
        return rootService.calculateSizeOrNull(src) ?: dataType.getDisplayStatsFor(p.displayStats)
    }

    /** 读取 [p] 当前已存的某一项大小，用于统计失败时保留旧值。 */
    private fun DataType.getDisplayStatsFor(stats: PackageDataStats): Long = when (this) {
        DataType.PACKAGE_APK -> stats.apkBytes
        DataType.PACKAGE_USER -> stats.userBytes
        DataType.PACKAGE_USER_DE -> stats.userDeBytes
        DataType.PACKAGE_DATA -> stats.dataBytes
        DataType.PACKAGE_OBB -> stats.obbBytes
        DataType.PACKAGE_MEDIA -> stats.mediaBytes
        else -> 0
    }

    private fun getDataSrcDir(dataType: DataType, userId: Int) = dataType.srcDir(userId)

    private suspend fun getPackageSourceDir(packageName: String, userId: Int) =
        rootService.getPackageSourceDir(packageName, userId).let { list ->
            if (list.isNotEmpty()) PathUtil.getParentPath(list[0]) else ""
        }

    private suspend fun getLocalAppDataSrcDir(p: PackageEntity, dataType: DataType) =
        if (dataType == DataType.PACKAGE_APK) getPackageSourceDir(
            packageName = p.packageName, userId = p.userId
        ) else
            // 与备份链路（PackagesBackupUtil.resolveDataSrcDir）走同一套视图解析：
            // app mount namespace 下 /data/user/<id>、/data/user_de/<id> 的目录项被 ROM 隔离成
            // 只含本应用，直接扫描名义路径会判不存在 → 详情页 USER / USER_DE 恒为 0。
            // 额外覆盖「数据目录名被随机化」的设备（PackageManager 的 dataDir 才是真实路径）。
            DataDirResolver.resolvePackageDataDir(
                primary = getDataSrcDir(dataType = dataType, userId = p.userId),
                dataType = dataType,
                userId = p.userId,
                packageName = p.packageName,
                rootService = rootService,
            )

    /**
     * @author <a href="https://github.com/MuntashirAkon">@MuntashirAkon</a>
     */
    suspend fun launchApp(packageName: String, userId: Int) {
        val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as LauncherApps
        val user = rootService.getUserHandle(userId)
        if (launcherApps.isPackageEnabled(packageName, user).not()) {
            // Package not enabled
            withMainContext {
                Toast.makeText(
                    context, context.getString(R.string.app_is_frozen), Toast.LENGTH_SHORT
                ).show()
            }
            return
        }
        val activityInfoList = launcherApps.getActivityList(packageName, user)
        if (activityInfoList.isEmpty()) {
            // No activities
            withMainContext {
                Toast.makeText(
                    context, context.getString(R.string.no_activities_found), Toast.LENGTH_SHORT
                ).show()
            }
            return
        }

        // Return the first openable activity
        val info = activityInfoList[0]
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            .setComponent(info.componentName)

        context.startActivity(intent)
    }

    private fun getArchiveSrc(dstDir: String, dataType: DataType, ct: CompressionType) =
        "${dstDir}/${dataType.type}.${ct.suffix}"

    suspend fun calculateLocalAppArchiveSize(app: PackageEntity) {
        DataType.PACKAGE_APK.let { calculateLocalAppArchiveSize(app, it) }
        DataType.PACKAGE_USER.let { calculateLocalAppArchiveSize(app, it) }
        DataType.PACKAGE_USER_DE.let { calculateLocalAppArchiveSize(app, it) }
        DataType.PACKAGE_DATA.let { calculateLocalAppArchiveSize(app, it) }
        DataType.PACKAGE_OBB.let { calculateLocalAppArchiveSize(app, it) }
        DataType.PACKAGE_MEDIA.let { calculateLocalAppArchiveSize(app, it) }
        appsDao.upsert(app)
    }

    private suspend fun calculateLocalAppArchiveSize(p: PackageEntity, dataType: DataType) {
        val baseDir = if (p.indexInfo.backupDir.endsWith("/restore/")) {
            // 恢复场景：使用restore目录 + apps子目录
            p.indexInfo.backupDir + "apps"
        } else {
            // 在 Restic 架构下，不应该有其他场景
            throw IllegalStateException("Unexpected backup scenario in Restic architecture")
        }

        val archivePath = getArchiveSrc(
            "${baseDir}/${p.archivesRelativeDir}",
            dataType,
            p.indexInfo.compressionType
        )

        val size = rootService.calculateSize(archivePath)

        // 更新对应的数据类型大小
        when (dataType) {
            DataType.PACKAGE_APK -> p.displayStats.apkBytes = size
            DataType.PACKAGE_USER -> p.displayStats.userBytes = size
            DataType.PACKAGE_USER_DE -> p.displayStats.userDeBytes = size
            DataType.PACKAGE_DATA -> p.displayStats.dataBytes = size
            DataType.PACKAGE_OBB -> p.displayStats.obbBytes = size
            DataType.PACKAGE_MEDIA -> p.displayStats.mediaBytes = size
            else -> {
                // 对于其他数据类型，可以选择忽略或记录日志
                LogUtil.log { "AppsRepo" to "Unhandled data type: ${dataType.type}" }
            }
        }
    }

    // 添加云端应用完整大小计算
    // 注意：必须只开一次 cloud client。旧实现每个数据类型各调一次 withClient，
    // 云端会建立 6 次连接/会话，进入详情页时表现为明显卡顿（云端最明显）。
    suspend fun calculateCloudAppArchiveSize(cloudName: String, app: PackageEntity) {
        runCatching {
            cloudRepo.withClient(cloudName) { client, entity ->
                val remoteAppsDir = pathUtil.getCloudRemoteAppsDir(entity.remoteKey)
                val baseDir = "${remoteAppsDir}/${app.archivesRelativeDir}"

                fun sizeOf(dataType: DataType): Long = runCatching {
                    val archivePath = getArchiveSrc(baseDir, dataType, app.indexInfo.compressionType)
                    if (client.exists(archivePath)) client.size(archivePath) else 0L
                }.getOrDefault(0L)

                app.displayStats.apkBytes = sizeOf(DataType.PACKAGE_APK)
                app.displayStats.userBytes = sizeOf(DataType.PACKAGE_USER)
                app.displayStats.userDeBytes = sizeOf(DataType.PACKAGE_USER_DE)
                app.displayStats.dataBytes = sizeOf(DataType.PACKAGE_DATA)
                app.displayStats.obbBytes = sizeOf(DataType.PACKAGE_OBB)
                app.displayStats.mediaBytes = sizeOf(DataType.PACKAGE_MEDIA)
            }
        }.withLog()
        appsDao.upsert(app)
    }

    suspend fun protectApp(
        cloudName: String?,
        app: PackageEntity,
        onProgress: ((currentPart: Int, totalParts: Int, currentFile: Int, totalFiles: Int) -> Unit)? = null
    ) {
        if (cloudName.isNullOrEmpty().not()) {
            cloudName?.apply {
                protectCloudApp(this, app, onProgress)
            }
        } else {
            protectLocalApp(app)
        }
    }

    private suspend fun protectLocalApp(app: PackageEntity) {
        val protectedApp = app.copy(
            extraInfo = app.extraInfo.copy(isProtected = true)
        )
        appsDao.update(protectedApp)
    }

    private suspend fun protectCloudApp(
        cloudName: String,
        app: PackageEntity,
        onProgress: ((currentPart: Int, totalParts: Int, currentFile: Int, totalFiles: Int) -> Unit)? = null
    ) = runCatching {
        val protectedApp = app.copy(
            extraInfo = app.extraInfo.copy(isProtected = true)
        )
        appsDao.update(protectedApp)
    }.withLog()

    suspend fun delete(id: Long) {
        appsDao.delete(id)
    }

    suspend fun deleteApp(cloudName: String?, app: PackageEntity) {
        if (cloudName.isNullOrEmpty().not()) {
            cloudName?.apply {
                deleteCloudApp(this, app)
            }
        } else {
            deleteLocalApp(app)
        }
    }

    private suspend fun deleteLocalApp(app: PackageEntity) {
        val appsDir = pathUtil.getLocalBackupAppsDir()
        val src = "${appsDir}/${app.archivesRelativeDir}"
        if (rootService.deleteRecursively(src)) {
            appsDao.delete(app.id)
        }
    }

    private suspend fun deleteCloudApp(cloudName: String, app: PackageEntity) = runCatching {
        cloudRepo.withClient(cloudName) { client, entity ->
            val remote = entity.remoteKey
            val remoteAppsDir = pathUtil.getCloudRemoteAppsDir(remote)
            val src = "${remoteAppsDir}/${app.archivesRelativeDir}"

            // 直接调用 deleteRecursively,不检查 exists
            val isDeleted = client.deleteRecursively(src)

            if (isDeleted) {
                // 使用 try-catch 包裹数据库操作,防止闪退
                try {
                    appsDao.delete(app.id)
                } catch (e: Exception) {
                    LogUtil.log { "AppsRepo" to "Failed to delete from database: ${e.message}" }
                    // 即使数据库删除失败,也不抛出异常,因为 S3 文件已经删除
                }
            }
        }
    }.withLog()
}