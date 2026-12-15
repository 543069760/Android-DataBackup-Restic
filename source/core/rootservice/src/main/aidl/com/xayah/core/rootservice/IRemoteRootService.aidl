package com.xayah.core.rootservice;

import com.xayah.core.rootservice.parcelables.StatFsParcelable;
import com.xayah.core.rootservice.parcelables.StorageStatsParcelable;
import com.xayah.core.model.database.PackagePermission;
import com.xayah.core.rootservice.ICallback;

interface IRemoteRootService {
    StatFsParcelable readStatFs(String path);
    boolean mkdirs(String path);
    boolean copyRecursively(String path, String targetPath, boolean overwrite);
    boolean copyTo(String path, String targetPath, boolean overwrite);
    boolean renameTo(String src, String dst);
    boolean exists(String path);
    boolean createNewFile(String path);
    boolean deleteRecursively(String path);
    List<String> listFilePaths(String path, boolean listFiles, boolean listDirs);
    ParcelFileDescriptor readText(String path);
    ParcelFileDescriptor readBytes(String path);
    long calculateSize(String path);
    void clearEmptyDirectoriesRecursively(String path);
    void setAllPermissions(String src);
    int[] getUidGid(String path);

    ParcelFileDescriptor getInstalledPackagesAsUser(int flags, int userId);
    /**
     * 一次性采集所有用户的已安装应用，返回精简快照（InstalledAppsSnapshotCodec 字节协议）。
     * knownDigest 为 app 侧上轮基线；forceFull 跳过变更检测强制全量；schema 用于让 root 侧缓存失效。
     */
    ParcelFileDescriptor getInstalledAppsSnapshot(String knownDigest, boolean forceFull, int schema);
    PackageInfo getPackageInfoAsUser(String packageName, int flags, int userId);
    void grantRuntimePermission(String packageName, String permName, in UserHandle user);
    void revokeRuntimePermission(String packageName, String permName, in UserHandle user);
    int getPermissionFlags(String packageName, String permName, in UserHandle user);
    int callTarCli(String stdOut, String stdErr, in String[] argv);
    String backupTarToRustic(String repositoryPath, String password, String filename,
        in String[] argv, in List<String> tags, in Map options, ICallback callback, long cancelId);
    void updatePermissionFlags(String packageName, String permName, in UserHandle user, int flagMask, int flagValues);
    List<String> getPackageSourceDir(String packageName, int userId);
    boolean queryInstalled(String packageName, int userId);
    int getPackageUid(String packageName, int userId);
    boolean isUserUnlocked(int userId);
    List<String> getPackageDataDirs(String packageName, int userId);
    UserHandle getUserHandle(int userId);
    StorageStatsParcelable queryStatsForPackage(in PackageInfo packageInfo, in UserHandle user);
    List<UserInfo> getUsers();
    List<String> getUserListVerbose();
    int createUser(String name);
    boolean removeUser(int userId);
    boolean startUser(int userId);
    ParcelFileDescriptor walkFileTree(String path);
    PackageInfo getPackageArchiveInfo(String path);
    String getPackageSsaidAsUser(String packageName, int uid, int userId);
    void setPackageSsaidAsUser(String packageName, int uid, int userId, String ssaid);
    /**
     * 返回是否真的设置了电源模式。
     * allowRiskyPath 由调用方声明「此刻没有长任务（备份/恢复流）在途」，只有为 true 时
     * 守护进程才允许首次验证 DisplayControl 那条可能 abort 的路径。
     */
    boolean setDisplayPowerMode(int mode, boolean allowRiskyPath);
    int getScreenOffTimeout();
    void setScreenOffTimeout(int timeout);
    void forceStopPackageAsUser(String packageName, int userId);
    void setApplicationEnabledSetting(in String packageName, in int newState, int flags, int userId, String callingPackage);
    int getApplicationEnabledSetting(in String packageName, int userId);
    List<PackagePermission> getPermissions(in PackageInfo packageInfo);
    void setOpsMode(int code, int uid, String packageName, int mode);

    String calculateMD5(String src);

    // Rustic
    String getRusticVersion();
    void initRusticRepository(String repositoryPath, String password, in Map options);
    boolean rusticRepositoryExists(String repositoryPath, in Map options);
    String rusticRepositoryConfigId(String repositoryPath, in Map options);
    void validateRusticRepository(String repositoryPath, String password, in Map options);
    String createRusticSnapshot(String repositoryPath, String password, in List<String> sourcePaths, in List<String> tags, in Map options, ICallback callback, long cancelId);
            void cancelRusticBackup(long cancelId);
        // 兜底：协作式取消无效时，从 root 进程内部硬杀自己
        void forceStopSelf();
    void restoreRusticSnapshot(String repositoryPath, String password, String snapshotId, String destinationPath, in Map options, String includeGlob, ICallback callback);
    // 批量解快照：一次打开仓库解 N 个快照，返回逗号分隔的布尔串（如 "true,false,true"），与三个数组按下标对应
    String restoreRusticSnapshotsBatch(String repositoryPath, String password, in List<String> snapshotIds, in List<String> destinationPaths, in List<String> includeGlobs, in Map options);
    void checkRusticRepository(String repositoryPath, String password, in Map options);
    void forgetRusticSnapshot(String repositoryPath, String password, in Map options, String snapshotId);

    String setRusticSnapshotNote(String repositoryPath, String password, in Map options, String snapshotId, String note);
    void pruneRusticRepository(String repositoryPath, String password, in Map options, String maxUnused, boolean instantDelete);
    void listRusticSnapshotsDb(String repositoryPath, String password, in Map options, String dbPath);
    String opendalList(String scheme, String path, in Map options);
    void opendalCreateDir(String scheme, String path, in Map options);
    // rclone (librclone gomobile) —— 通用 RPC 透传，status!=200 时在 impl 抛异常
    String rcloneRpc(String method, String input);
    // 只读账务统计专用（core/stats、core/stats-reset）：不走 lock，可与 createRusticSnapshot 并发
    String rcloneRpcNoLock(String method, String input);
}