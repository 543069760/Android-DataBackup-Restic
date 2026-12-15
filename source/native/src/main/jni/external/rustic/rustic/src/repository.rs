use std::collections::{BTreeMap, HashMap};
use std::str::FromStr;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};

use rusqlite::{Connection, params};
use rustic_backend::{BackendOptions, OpenDALBackend};
use std::os::unix::io::FromRawFd;

use rustic_core::{
    BackupOptions, CheckOptions, ConfigOptions, Credentials, Excludes, FdSource,
    IndexedFullStatus, KeyOptions, LimitOption, LocalDestination, LsOptions, OpenStatus, PathList,
    PruneOptions, Repository, RepositoryBackends, RepositoryOptions, RestoreOptions,
    SnapshotOptions, StringList, WriteBackend,
    repofile::SnapshotModification,
};

use crate::Result;
use crate::progress::{AndroidProgressBars, RusticProgressCallback, SharedProgress};
/// 压缩配置保留 key，必须与 Kotlin 侧 ResticCompression.kt 中的常量逐字节一致：
///   const val COMPRESSION_KEY = "__databackup_compression__"
/// 该 key 仅用于在 init_repository 里读取压缩级别，绝不能进入 opendal 后端配置，
/// 因此 backends()/backends_with_progress() 会在构造后端前把它过滤掉。
const COMPRESSION_KEY: &str = "__databackup_compression__";

/// extra_verify 保留 key，必须与 Kotlin 侧 ResticExtraVerify.kt 中的常量逐字节一致：
///   const val EXTRA_VERIFY_KEY = "__databackup_extra_verify__"
/// 语义与 COMPRESSION_KEY 相同：只在 init_repository / set_extra_verify 中使用，
/// 绝不能进入 opendal 后端配置，故 backends()/backends_with_progress() 同样会过滤掉它。
const EXTRA_VERIFY_KEY: &str = "__databackup_extra_verify__";

pub fn init_repository(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
) -> Result<()> {
    let credentials = Credentials::password(password);

    // 压缩配置语义（"配置层"，对应 rustic_core ConfigOptions.set_compression）：
    //   - key 缺失          -> compression = None -> 不设 set_compression -> rustic v2 默认压缩
    //   - COMPRESSION_KEY=0 -> Some(0)            -> 关闭压缩
    //   - COMPRESSION_KEY=N -> Some(N) (1..=22)   -> 指定 zstd 级别
    // 切勿混淆：config 层 Some(0)=关闭压缩；而"不设字段"才是走 rustic 默认（仍压缩）。二者结果相反。
    let compression = options.get(COMPRESSION_KEY).and_then(|v| v.parse::<i32>().ok());
    log::info!(
        "[ResticCompression] init_repository path={} compression={:?}",
        repository_path,
        compression
    );

    // 基于默认 ConfigOptions，仅当显式给出 compression 时才写 set_compression。
    let mut config = ConfigOptions::default();
    match compression {
        Some(level) => {
            config.set_compression = Some(level);
            log::info!("[ResticCompression] applied set_compression={}", level);
        }
        None => {
            log::info!("[ResticCompression] no explicit compression -> rustic default");
        }
    }

    // extra_verify 语义（写入路径自验证，对应 rustic_core ConfigOptions.set_extra_verify）：
    //   - key 缺失            -> 不设字段 -> 保持 rustic 默认 true（写入时逐 blob 解密+解压+比对）
    //   - EXTRA_VERIFY_KEY=0  -> Some(false) -> 关闭自验证（写吞吐约翻倍）
    //   - 其它值              -> Some(true)  -> 显式开启
    // 注意：ConfigOptions::apply 里是 config.extra_verify = self.set_extra_verify 的无条件赋值，
    // 因此"不改动"只能靠不调用 apply/不设字段，绝不能传 None 绕过（None 会写回 None→读回 true）。
    if let Some(v) = options.get(EXTRA_VERIFY_KEY) {
        let enabled = !matches!(v.as_str(), "0" | "false");
        config.set_extra_verify = Some(enabled);
        log::info!("[ResticExtraVerify] applied set_extra_verify={}", enabled);
    } else {
        log::info!("[ResticExtraVerify] no explicit extra_verify -> rustic default (true)");
    }

    Repository::new(
        &RepositoryOptions::default(),
        &backends(repository_path, options, no_cancel(), 0)?,
    )?
    .init(&credentials, &KeyOptions::default(), &config)?;

    Ok(())
}

pub fn repository_exists(
    repository_path: &str,
    options: &HashMap<String, String>,
) -> Result<bool> {
    let repo = Repository::new(
        &RepositoryOptions::default(),
        &backends(repository_path, options, no_cancel(), 0)?,
    )?;

    Ok(repo.config_id()?.is_some())
}

pub fn repository_config_id(
    repository_path: &str,
    options: &HashMap<String, String>,
) -> Result<Option<String>> {
    let repo = Repository::new(
        &RepositoryOptions::default(),
        &backends(repository_path, options, no_cancel(), 0)?,
    )?;

    // config_id() -> Option<Id>；有 config 时转成 64 位十六进制字符串，无则 None
    Ok(repo.config_id()?.map(|id| id.to_hex().as_str().to_string()))
}

pub fn validate_repository(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
) -> Result<()> {
    open_repository(repository_path, password, options)?;

    Ok(())
}

pub fn create_snapshot(
    repository_path: &str,
    password: &str,
    source_paths: &[String],
    tags: &[String],
    options: &HashMap<String, String>,
    cancel_id: i64,
) -> Result<String> {
    let cancel = crate::cancel::register(cancel_id);
    log::info!("[RusticCancel] register id={}", cancel_id);

    let result = (|| -> Result<String> {
        let repo = Repository::new(
            &RepositoryOptions::default(),
            &backends(repository_path, options, cancel.clone(), cancel_id)?,
        )?
        .open(&Credentials::password(password))?;
        create_snapshot_from_repository(repo, source_paths, tags, cancel.clone())
    })();

    crate::cancel::unregister(cancel_id);
    log::info!("[RusticCancel] unregister id={}", cancel_id);
    result
}

pub fn create_snapshot_with_progress<C: RusticProgressCallback>(
    repository_path: &str,
    password: &str,
    source_paths: &[String],
    tags: &[String],
    options: &HashMap<String, String>,
    callback: C,
    cancel_id: i64,
) -> Result<String> {
    // 只 register 一次；这个 flag 既给后端 wrapper 用，也给 repo.backup 用。
    let cancel = crate::cancel::register(cancel_id);
    log::info!("[RusticCancel] register id={}", cancel_id);

    let shared = Arc::new(SharedProgress::new(Arc::new(callback)));
    let counter: Arc<AtomicU64> = Arc::new(AtomicU64::new(0));

    // 关键修复：把 cancel flag 传进去，opendal 后端才会被 wrap_write_backends 包住。
    // 失败时必须 unregister——此时 poll 线程尚未 spawn，只需注销 cancel 注册，
    // 否则 cancel map 里残留条目，同一 cancel_id 复用时行为不确定。
    let backends = match backends_with_progress(
        repository_path, options, counter.clone(), cancel.clone(), cancel_id,
    ) {
        Ok(b) => b,
        Err(e) => {
            crate::cancel::unregister(cancel_id);
            log::info!("[RusticCancel] unregister id={} (backends err)", cancel_id);
            return Err(e);
        }
    };

    let stop = Arc::new(AtomicBool::new(false));
    let poll_handle = {
        let shared = shared.clone();
        let counter = counter.clone();
        let stop = stop.clone();
        std::thread::spawn(move || {
            while !stop.load(Ordering::Relaxed) {
                shared.set_written_absolute(counter.load(Ordering::Relaxed));
                std::thread::sleep(std::time::Duration::from_millis(200));
            }
        })
    };

    let repo = Repository::new_with_progress(
        &RepositoryOptions::default(),
        &backends,
        AndroidProgressBars::new(shared.clone()),
    )
    .and_then(|r| r.open(&Credentials::password(password)));

    let result = match repo {
        Ok(repo) => create_snapshot_from_repository(repo, source_paths, tags, cancel.clone()),
        Err(e) => Err(e.into()),
    };

    stop.store(true, Ordering::Relaxed);
    let _ = poll_handle.join();
    shared.set_written_absolute(counter.load(Ordering::Relaxed));
    shared.finish();

    crate::cancel::unregister(cancel_id);
    log::info!("[RusticCancel] unregister id={}", cancel_id);
    result
}

fn create_snapshot_from_repository(
    repo: Repository<OpenStatus>,
    source_paths: &[String],
    tags: &[String],
    cancel: Arc<AtomicBool>,
) -> Result<String> {
    let repo = repo.to_indexed_ids()?;
    let source = source_paths
        .iter()
        .map(std::path::PathBuf::from)
        .collect::<PathList>()
        .sanitize()?;
    let snapshot_options = tags
        .iter()
        .try_fold(SnapshotOptions::default(), |options, tag| {
            options.add_tags(tag)
        })?;

    log::info!("[RusticCancel] repo.backup start");

    match repo.backup(
        &BackupOptions::default(),
        &source,
        snapshot_options.to_snapshot()?,
        &cancel,
    ) {
        Ok(snapshot) => {
            log::info!("[RusticCancel] repo.backup ok");
            Ok(snapshot.id.to_string())
        }
        Err(e) => {
            if cancel.load(std::sync::atomic::Ordering::SeqCst) {
                log::info!("[RusticCancel] repo.backup cancelled, override msg to cancel");
                return Err("The backup was cancelled by the user.".into());
            }
            log::info!("[RusticCancel] repo.backup err={e}");
            Err(e.into())
        }
    }
}

/// fd 直通流式备份：tar stdout 经 pipe 直接喂给 rustic，tar 归档不落盘。
///
/// 与 create_snapshot_with_progress 的差异仅在于备份源：
/// 后者传 PathList（磁盘文件路径集合），本函数传 FdSource（pipe 读端 fd）。
///
/// 返回值：JSON 字符串 {"snapshotId":"<hex>","fedBytes":<u64>}，
/// fedBytes 是 rustic 实际从 fd 读到的字节数，供 Kotlin 侧与 tar --totals 对账。
/// 注意：即使返回 Err，已写入仓库的 pack 仍可能存在（孤儿数据，等 prune 回收），
/// 若错误发生在快照提交之后，JSON 里的 snapshotId 不可得，由 Kotlin 侧按 fedBytes/totals 判定后另行 forget。
///
/// fd 所有权约定：本函数接管 fd——正常路径在 to_indexed_ids 成功后
/// 立即转为 File 并交给 FdSource 持有；to_indexed_ids / repo open 失败时
/// 由本函数显式 close；调用方（RemoteRootServiceImpl）在任何情况下都不要重复关闭。
pub fn create_snapshot_from_fd_with_progress<C: RusticProgressCallback>(
    repository_path: &str,
    password: &str,
    fd: std::os::unix::io::RawFd,
    stdin_filename: &str,
    tags: &[String],
    options: &HashMap<String, String>,
    callback: C,
    cancel_id: i64,
) -> Result<String> {
    // 只 register 一次；这个 flag 既给后端 wrapper 用，也给 backup 用。
    let cancel = crate::cancel::register(cancel_id);
    log::info!("[RusticCancel] register id={} (fd source)", cancel_id);

    let shared = Arc::new(SharedProgress::new(Arc::new(callback)));
    let counter: Arc<AtomicU64> = Arc::new(AtomicU64::new(0));

    // 与 create_snapshot_with_progress 相同：cancel flag 传进后端 wrapper。
    // 失败时必须 unregister——此时 poll 线程尚未 spawn，只需注销 cancel 注册，
    // 否则 cancel map 里残留条目，同一 cancel_id 复用时行为不确定。
    let backends = match backends_with_progress(
        repository_path,
        options,
        counter.clone(),
        cancel.clone(),
        cancel_id,
    ) {
        Ok(b) => b,
        Err(e) => {
            crate::cancel::unregister(cancel_id);
            log::info!(
                "[RusticCancel] unregister id={} (fd source, backends err)",
                cancel_id
            );
            return Err(e);
        }
    };

    let stop = Arc::new(AtomicBool::new(false));
    let poll_handle = {
        let shared = shared.clone();
        let counter = counter.clone();
        let stop = stop.clone();
        std::thread::spawn(move || {
            while !stop.load(Ordering::Relaxed) {
                shared.set_written_absolute(counter.load(Ordering::Relaxed));
                std::thread::sleep(std::time::Duration::from_millis(200));
            }
        })
    };

    let repo = Repository::new_with_progress(
        &RepositoryOptions::default(),
        &backends,
        AndroidProgressBars::new(shared.clone()),
    )
    .and_then(|r| r.open(&Credentials::password(password)));

    // rustic 侧实际读到的字节数，由 FdSource 内的 CountingFdReader 累计，
    // 用于 Kotlin 侧与 tar stderr 里 "Total bytes written: N" 做完整性对账。
    let fed: Arc<AtomicU64> = Arc::new(AtomicU64::new(0));

    let result = match repo {
        Ok(repo) => {
            // 与 create_snapshot_from_repository 同构，但 source 换 FdSource。
            let repo = match repo.to_indexed_ids() {
                Ok(r) => r,
                Err(e) => {
                    drop(unsafe { std::fs::File::from_raw_fd(fd) }); // 关 fd，防泄漏
                    stop.store(true, Ordering::Relaxed);
                    let _ = poll_handle.join();
                    shared.set_written_absolute(counter.load(Ordering::Relaxed));
                    shared.finish();
                    crate::cancel::unregister(cancel_id);
                    return Err(e.into());
                }
            };

            let backup_path = std::path::PathBuf::from(stdin_filename);
            let file = unsafe { std::fs::File::from_raw_fd(fd) };
            // BufReader 已内置在 FdSource::entries() 内（fdsource.rs 的 FD_BUF_CAPACITY），
            // 这里直接传裸 File——缓冲层只能有一处，否则 fed 计数位置和类型都会对不上。
            let source = FdSource::new(backup_path.clone(), file, fed.clone());

            let snapshot_options = match tags
                .iter()
                .try_fold(SnapshotOptions::default(), |opts, tag| opts.add_tags(tag))
            {
                Ok(o) => o,
                Err(e) => {
                    drop(source); // 连带关 fd
                    stop.store(true, Ordering::Relaxed);
                    let _ = poll_handle.join();
                    shared.set_written_absolute(counter.load(Ordering::Relaxed));
                    shared.finish();
                    crate::cancel::unregister(cancel_id);
                    return Err(e.into());
                }
            };

            // to_snapshot 失败同样要全清理：drop(source) 关 fd、停 poll 线程、注销 cancel。
            let snap = match snapshot_options.to_snapshot() {
                Ok(s) => s,
                Err(e) => {
                    drop(source); // 连带关 fd
                    stop.store(true, Ordering::Relaxed);
                    let _ = poll_handle.join();
                    shared.set_written_absolute(counter.load(Ordering::Relaxed));
                    shared.finish();
                    crate::cancel::unregister(cancel_id);
                    return Err(e.into());
                }
            };

            log::info!("[RusticCancel] repo.backup_from_source start (fd={})", fd);

            // fd 直通语义下禁用 parent 匹配与源大小预扫描：
                        // - parent_opts.force：FdSource 的 node 元数据恒为"零元数据"
                        //   （size=0/mtime 空），archiver/parent.rs 的 is_parent 按
                        //   node_type+size+mtime+ctime+inode 比对 parent tree 同名节点，
                        //   凡历史快照存在 apk.tar/user.tar 即 Matched 跳读 → fedBytes=0
                        //   且快照复用（甚至跨应用串用）父节点 blob。pipe 内容每次都可能
                        //   不同，没有可比对的 stat，必须强制全量读取；blob 级 dedup 由
                        //   index 去重自动生效，不受影响。
                        // - no_scan：源是 pipe fd，ReadSource::size() 的探测无意义且可能
                        //   消费数据，禁用以省一次徒劳扫描。
                        let backup_opts = BackupOptions::default()
                            .no_scan(true)
                            .parent_opts(rustic_core::ParentOptions::default().force(true));

                        match repo.backup_from_source(
                            &backup_opts,
                            &source,
                            std::slice::from_ref(&backup_path),
                            snap,
                            &cancel,
                        ) {
                Ok(snapshot) => Ok(format!(
                    "{{\"snapshotId\":\"{}\",\"fedBytes\":{}}}",
                    snapshot.id.to_string(),
                    fed.load(Ordering::Relaxed)
                )),
                Err(e) => {
                    if cancel.load(Ordering::SeqCst) {
                        log::info!("[RusticCancel] backup_from_source cancelled");
                        Err("The backup was cancelled by the user.".into())
                    } else {
                        log::info!(
                            "[RusticCancel] backup_from_source err={e} fed={}",
                            fed.load(Ordering::Relaxed)
                        );
                        Err(e.into())
                    }
                }
            }
        }
        Err(e) => {
            // repo 没打开成功，FdSource 未构造，fd 没人接管 → 这里显式关。
            drop(unsafe { std::fs::File::from_raw_fd(fd) });
            Err(e.into())
        }
    };

    stop.store(true, Ordering::Relaxed);
    let _ = poll_handle.join();
    shared.set_written_absolute(counter.load(Ordering::Relaxed));
    shared.finish();

    crate::cancel::unregister(cancel_id);
    log::info!("[RusticCancel] unregister id={} (fd source)", cancel_id);
    result
}

pub fn restore_snapshot(
    repository_path: &str,
    password: &str,
    snapshot_id: &str,
    destination_path: &str,
    options: &HashMap<String, String>,
) -> Result<()> {
    let repo = open_repository(repository_path, password, options)?.to_indexed()?;
    let node = repo.node_from_snapshot_path(snapshot_id, |_| true)?;
    let ls_options = LsOptions::default();
    let nodes = repo.ls(&node, &ls_options)?;
    let destination = LocalDestination::new(destination_path, true, !node.is_dir())?;
    let restore_options = RestoreOptions::default();
    let restore_plan =
        repo.prepare_restore(&restore_options, nodes.clone(), &destination, false)?;

    repo.restore(restore_plan, &restore_options, nodes, &destination)?;

    Ok(())
}

/// 批量解快照：只打开一次仓库（open + to_indexed 的固定开销只付一次），
/// 然后对每个 item 复用同一个 `Repository<IndexedFullStatus>` 依次解包。
///
/// `items` 每项为 `(snapshot_id, destination_path, include_glob)`，
/// `include_glob` 为 `None` 表示不过滤，`Some(g)` 表示只解匹配 `g` 的路径
/// （restic 风格 include 语义，内部拼成 `!g` 传给 Excludes）。
///
/// 返回与 `items` 等长的结果向量：`true` 表示该条成功，`false` 表示失败。
/// 单条失败不会中断后续条目，便于调用方按 index 清理失败目录。
pub fn restore_snapshots_batch(
    repository_path: &str,
    password: &str,
    items: &[(String, String, Option<String>)],
    options: &HashMap<String, String>,
) -> Result<Vec<bool>> {
    if items.is_empty() {
        return Ok(Vec::new());
    }

    let repo = open_repository(repository_path, password, options)?.to_indexed()?;
    let mut results = Vec::with_capacity(items.len());
    for (snapshot_id, destination_path, include_glob) in items {
        // 空 snapshotId 表示该组没有对应快照（如只有 media 没有 config），直接记失败
        if snapshot_id.is_empty() {
            results.push(false);
            continue;
        }
        let r = restore_one(&repo, snapshot_id, destination_path, include_glob.as_deref());
        if let Err(e) = &r {
            log::warn!("[BatchRestore] snapshot={snapshot_id} failed: {e}");
        }
        results.push(r.is_ok());
    }
    Ok(results)
}

/// 单条解包，逻辑与 `restore_snapshot` 一致，但复用外部已打开的仓库句柄。
fn restore_one(
    repo: &Repository<IndexedFullStatus>,
    snapshot_id: &str,
    destination_path: &str,
    include_glob: Option<&str>,
) -> Result<()> {
    let node = repo.node_from_snapshot_path(snapshot_id, |_| true)?;

    // include 语义用 restic 风格的 "!" 前缀（纯 pattern 为 exclude）。
    let ls_options = match include_glob {
        Some(glob) => {
            LsOptions::default().excludes(Excludes::default().globs(vec![format!("!{glob}")]))
        }
        None => LsOptions::default(),
    };
    let nodes = repo.ls(&node, &ls_options)?;

    let destination = LocalDestination::new(destination_path, true, !node.is_dir())?;
    let restore_options = RestoreOptions::default();
    let restore_plan =
        repo.prepare_restore(&restore_options, nodes.clone(), &destination, false)?;

    repo.restore(restore_plan, &restore_options, nodes, &destination)?;

    Ok(())
}

pub struct RestorePlanStats {
    pub files_total: u64,
    pub bytes_total: u64,
    pub files_skipped: u64,
    pub bytes_skipped: u64,
}

pub fn restore_snapshot_with_progress<C: RusticProgressCallback>(
    repository_path: &str,
    password: &str,
    snapshot_id: &str,
    destination_path: &str,
    options: &HashMap<String, String>,
    include_glob: Option<&str>,
    callback: C,
) -> Result<RestorePlanStats> {
    // 复用 backup 那套 ProgressBars：字节进度自动经 callback.on_progress 回传。
    // restore 不挂 ProgressLayer（无写出统计需求），只走读取进度。
    let repo =
        open_repository_with_progress(repository_path, password, options, callback)?
            .to_indexed()?;

    let node = repo.node_from_snapshot_path(snapshot_id, |_| true)?;

    // glob 承载在 LsOptions(=TreeStreamerOptions) 的内嵌 Excludes.globs 上，
    // 且 include 语义要用 restic 风格的 "!" 前缀（纯 pattern 为 exclude）。
    let ls_options = match include_glob {
        Some(glob) => LsOptions::default()
            .excludes(Excludes::default().globs(vec![format!("!{glob}")])),
        None => LsOptions::default(),
    };
    let nodes = repo.ls(&node, &ls_options)?;

    let destination = LocalDestination::new(destination_path, true, !node.is_dir())?;
    let restore_options = RestoreOptions::default();
    let restore_plan =
        repo.prepare_restore(&restore_options, nodes.clone(), &destination, false)?;

    // 从 plan 一次性抽统计（字段名以你 fork 的 RestorePlan/RestoreStats 为准）
    let stats = RestorePlanStats {
        files_total:   restore_plan.stats.files.restore,
        bytes_total:   restore_plan.restore_size,
        files_skipped: restore_plan.stats.files.unchanged,
        bytes_skipped: restore_plan.matched_size,
    };

    repo.restore(restore_plan, &restore_options, nodes, &destination)?;
    Ok(stats)
}

pub fn check_repository(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
) -> Result<()> {
    let repo = open_repository(repository_path, password, options)?;

    repo.check(CheckOptions::default().trust_cache(true))?;

    Ok(())
}

pub fn forget_snapshot(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
    snapshot_id: &str,
) -> Result<()> {
    let repo = open_repository(repository_path, password, options)?;
    let snapshot = repo.get_snapshot_from_str(snapshot_id, |_| true)?;
    repo.delete_snapshots(&[snapshot.id])?;

    Ok(())
}

/// 改写某个快照的用户备注 tag（`note:` 前缀），保持其余 tag 原样。
///
/// restic 快照文件是内容寻址的：改了 tags 就等于换了文件，必然产生新 snapshot id。
/// 因此「改备注」在本仓库里是 **新建 + 删旧** 的原子替换：
///   1. 读出原快照，移除所有已有 `note:` tag；
///   2. `note` 非空时加入 `note:<note>`，为空则只做移除（= 删除备注）；
///   3. `save_snapshots_with_ids` 写入新快照并返回新 id，`delete_snapshots` 删除旧 id。
///
/// 只动 `note:` 前缀的 tag，业务 tag（`user_x-pkg-ts-type`）与其它自定义 tag 一律保留，
/// 不会影响既有解析逻辑。
///
/// 返回新旧快照 id 的 JSON：`{"oldId":"...","newId":"...","changed":true|false}`。
/// `changed=false` 表示备注本就相同，仓库未被改动（不产生新 id，避免无意义的历史膨胀）。
pub fn set_snapshot_note(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
    snapshot_id: &str,
    note: &str,
) -> Result<String> {
    let repo = open_repository(repository_path, password, options)?;
    let mut snapshot = repo.get_snapshot_from_str(snapshot_id, |_| true)?;
    let old_id = snapshot.id.to_string();

    // 只挑出 note: 前缀的 tag 作为待移除项，其余 tag 不参与任何修改
    let existing_note_tags = snapshot
        .tags
        .iter()
        .filter(|t| t.starts_with(NOTE_TAG_PREFIX))
        .map(|t| StringList::from_str(t))
        .collect::<std::result::Result<Vec<_>, _>>()?;

    let trimmed = note.trim();
    let desired = if trimmed.is_empty() {
        None
    } else {
        Some(format!("{NOTE_TAG_PREFIX}{trimmed}"))
    };

    // 备注已一致时直接返回，不写仓库（幂等，避免每次点开就产生新快照）
    let current_note = snapshot
        .tags
        .iter()
        .find(|t| t.starts_with(NOTE_TAG_PREFIX))
        .map(ToString::to_string);
    if current_note == desired {
        return Ok(format!(
            "{{\"oldId\":\"{old_id}\",\"newId\":\"{old_id}\",\"changed\":false}}"
        ));
    }

    let mut modification = SnapshotModification::default();
    if !existing_note_tags.is_empty() {
        modification = modification.remove_tags(existing_note_tags);
    }
    if let Some(ref new_tag) = desired {
        modification = modification.add_tags(vec![StringList::from_str(new_tag)?]);
    }
    let changed = snapshot.modify(&modification)?;
    if !changed {
        return Ok(format!(
            "{{\"oldId\":\"{old_id}\",\"newId\":\"{old_id}\",\"changed\":false}}"
        ));
    }

    // 写入新快照并直接拿到新 id：snapshot id 是「加密后密文」的哈希，nonce 随机，
    // 写之前无法预测，只能由写入方返回。「新建 + 删旧」的顺序保证中途失败最坏是
    // 留下一条重复快照（由 prune 清理），不会丢数据。
    // 旧 id 必须先在 save 之前取出 —— 新方法虽不改动入参，但保持这个顺序更直观。
    let old_snapshot_id = snapshot.id;
    let new_ids = repo.save_snapshots_with_ids(vec![snapshot])?;
    // 新快照此刻已落盘；删除旧 id 即完成「覆盖」
    repo.delete_snapshots(&[old_snapshot_id])?;

    // 直接使用写入返回的 id，不再 get_all_snapshots() 反查全仓库。
    // 反查会为每条快照各下载一次，在云端是可感知的主要耗时。
    let saved_id = new_ids
        .first()
        .map(ToString::to_string)
        .unwrap_or_else(|| old_id.clone());

    Ok(format!(
        "{{\"oldId\":\"{old_id}\",\"newId\":\"{saved_id}\",\"changed\":true}}"
    ))
}

/// 备注 tag 前缀，必须与 Kotlin 侧 ResticNoteTag.PREFIX 保持一致。
const NOTE_TAG_PREFIX: &str = "note:";

/// 改写既有仓库 config 文件中的 `extra_verify` 标志（不改 rustic_core 自身）。
///
/// 语义要点：
///   - `ConfigOptions::apply` 里 `config.extra_verify = self.set_extra_verify` 是无条件赋值，
///     因此这里必须显式写 `Some(enabled)`；传 `None`（如 `ConfigOptions::default()` 原样）
///     会把字段清空，下次 open 又按缺省读回 true。
///   - `apply_config` 只落盘 config、不更新当前已打开 Repository 的 dbe
///     （`set_extra_verify` 只在 open 时生效一次）。本函数内部 open 的仓库随后即释放，
///     作为独立调用天然满足"下次 open 生效"，不会污染正在进行的备份。
///   - 返回 `Ok(true)` = 配置确有变化并已写入；`Ok(false)` = 无变化（幂等，可重复调用）。
///   - append_only 仓库会被 rustic_core 直接拒绝（ErrorKind::AppendOnly），由调用方决定是否忽略。
pub fn set_extra_verify(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
    enabled: bool,
) -> Result<bool> {
    let mut repo = open_repository(repository_path, password, options)?;

    let mut config = ConfigOptions::default();
    config.set_extra_verify = Some(enabled);

    let changed = repo.apply_config(&config)?;
    log::info!(
        "[ResticExtraVerify] set_extra_verify path={} enabled={} changed={}",
        repository_path,
        enabled,
        changed
    );

    Ok(changed)
}

pub fn prune_repository(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
    max_unused: &str,
    instant_delete: bool,
) -> Result<()> {
    let repo = open_repository(repository_path, password, options)?;

    let limit: LimitOption = max_unused
        .parse()
        .map_err(|e| format!("invalid max_unused: {e}"))?;
    let prune_options = PruneOptions::default()
        .max_unused(limit)
        .instant_delete(instant_delete);

    let prune_plan = repo.prune_plan(&prune_options)?;
    repo.prune(&prune_options, prune_plan)?;

    Ok(())
}

/// 打开仓库，读取所有快照，直接写入一个 SQLite `.db` 文件。
/// schema（表 + `v_snapshots_full` 视图）逐字对齐 fork 的 `write_snapshots_as_sql`，
/// 供 Android 侧 `SQLiteDatabase.openDatabase` 直接 `rawQuery`。
pub fn list_snapshots_db(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
    db_path: &str,
) -> Result<()> {
    let repo = open_repository(repository_path, password, options)?;
    let snapshots = repo.get_all_snapshots()?;

    // 若目标已存在先删除，保证幂等
    let _ = std::fs::remove_file(db_path);
    let mut conn = Connection::open(db_path)?;
    conn.execute_batch(SCHEMA_SQL)?;

    let tx = conn.transaction()?;
    {
        let mut insert_snapshot = tx.prepare(
            "INSERT OR IGNORE INTO snapshots \
             (id, time, program_version, parent, tree, hostname, username, uid, gid, \
              original, label, description, delete_condition) \
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13)",
        )?;
        let mut insert_path =
            tx.prepare("INSERT OR IGNORE INTO snapshot_paths (snapshot_id, path) VALUES (?1, ?2)")?;
        let mut insert_tag =
            tx.prepare("INSERT OR IGNORE INTO snapshot_tags (snapshot_id, tag) VALUES (?1, ?2)")?;
        let mut insert_summary = tx.prepare(
            "INSERT OR IGNORE INTO snapshot_summaries (snapshot_id, total_bytes_processed) \
             VALUES (?1, ?2)",
        )?;

        for snap in &snapshots {
            let id = snap.id.to_string();

            insert_snapshot.execute(params![
                id,
                snap.time.to_string(),
                snap.program_version,
                snap.parent.as_ref().map(|p| p.to_string()),
                snap.tree.to_string(),
                snap.hostname,
                snap.username,
                snap.uid,
                snap.gid,
                snap.original.as_ref().map(|o| o.to_string()),
                snap.label,
                snap.description,
                format!("{:?}", snap.delete),
            ])?;

            for path in snap.paths.iter() {
                insert_path.execute(params![id, path])?;
            }
            for tag in snap.tags.iter() {
                insert_tag.execute(params![id, tag])?;
            }
            if let Some(summary) = &snap.summary {
                insert_summary.execute(params![id, summary.total_bytes_processed as i64])?;
            }
        }
    }
    tx.commit()?;

    Ok(())
}

/// schema 常量：4 张表 + `v_snapshots_full` 视图。
const SCHEMA_SQL: &str = r#"
CREATE TABLE IF NOT EXISTS snapshots (
    id TEXT PRIMARY KEY,
    time TEXT NOT NULL,
    program_version TEXT,
    parent TEXT,
    tree TEXT NOT NULL,
    hostname TEXT,
    username TEXT,
    uid INTEGER,
    gid INTEGER,
    original TEXT,
    label TEXT,
    description TEXT,
    delete_condition TEXT
);

CREATE TABLE IF NOT EXISTS snapshot_paths (
    snapshot_id TEXT NOT NULL,
    path TEXT NOT NULL,
    PRIMARY KEY (snapshot_id, path)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS snapshot_tags (
    snapshot_id TEXT NOT NULL,
    tag TEXT NOT NULL,
    PRIMARY KEY (snapshot_id, tag)
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS snapshot_summaries (
    snapshot_id TEXT PRIMARY KEY,
    total_bytes_processed INTEGER NOT NULL
);

CREATE VIEW IF NOT EXISTS v_snapshots_full AS
    SELECT
        s.*,
        (SELECT group_concat(path, char(31)) FROM snapshot_paths WHERE snapshot_id = s.id) AS paths_flat,
        (SELECT group_concat(tag, char(31)) FROM snapshot_tags WHERE snapshot_id = s.id) AS tags_flat,
        sum.total_bytes_processed AS total_bytes_processed
    FROM snapshots s
    LEFT JOIN snapshot_summaries sum ON sum.snapshot_id = s.id;
"#;

pub fn get_version() -> Result<String> {
    Ok(env!("CARGO_PKG_VERSION").to_string())
}

fn open_repository(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
) -> Result<Repository<OpenStatus>> {
    Ok(
        Repository::new(
            &RepositoryOptions::default(),
            &backends(repository_path, options, no_cancel(), 0)?,
        )?
        .open(&Credentials::password(password))?,
    )
}

fn open_repository_with_progress<C: RusticProgressCallback>(
    repository_path: &str,
    password: &str,
    options: &HashMap<String, String>,
    callback: C,
) -> Result<Repository<OpenStatus>> {
    let shared = Arc::new(SharedProgress::new(Arc::new(callback)));
    Ok(Repository::new_with_progress(
        &RepositoryOptions::default(),
        &backends(repository_path, options, no_cancel(), 0)?,
        AndroidProgressBars::new(shared),
    )?
    .open(&Credentials::password(password))?)
}

/// 只读路径用的永不翻转 flag（cancel_id=0 时 wrap_write_backends 直接返回原后端，零开销）。
fn no_cancel() -> Arc<AtomicBool> {
    Arc::new(AtomicBool::new(false))
}

fn backends(
    repository_path: &str,
    options: &HashMap<String, String>,
    flag: std::sync::Arc<std::sync::atomic::AtomicBool>,
    _cancel_id: i64,
) -> Result<RepositoryBackends> {
    // 剔除保留 key（压缩级别、extra_verify 开关）：它们只服务于 init_repository /
    // set_extra_verify，绝不能进入 opendal 后端配置，否则 BackendOptions::to_backends()
    // 可能因未知 key 报错。
    let options: BTreeMap<String, String> = options
        .iter()
        .filter(|(k, _)| k.as_str() != COMPRESSION_KEY && k.as_str() != EXTRA_VERIFY_KEY)
        .map(|(k, v)| (k.clone(), v.clone()))
        .collect();
    let backends = BackendOptions::default()
        .repository(repository_path)
        .options(options)
        .to_backends()?;
    Ok(crate::cancel_backend::wrap_write_backends(backends, flag))
}

/// backup 专用：opendal location（如 `opendal:cos`）用 OpenDALBackend::new_with_progress
/// 挂 ProgressLayer，使写出进度按 multipart part 递增而非按整 pack 跳变；
/// 非 opendal（本地裸文件系统路径）回退到原 `backends()`，行为与迁移前一致、不注入 counter。
fn backends_with_progress(
    repository_path: &str,
    options: &HashMap<String, String>,
    counter: Arc<AtomicU64>,
    flag: Arc<AtomicBool>,
    cancel_id: i64,
) -> Result<RepositoryBackends> {
    if let Some(path) = repository_path.strip_prefix("opendal:") {
        // 同样剔除保留 key（压缩级别、extra_verify 开关），避免污染 opendal 配置。
        let options: BTreeMap<String, String> = options
            .iter()
            .filter(|(k, _)| k.as_str() != COMPRESSION_KEY && k.as_str() != EXTRA_VERIFY_KEY)
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        let backend = OpenDALBackend::new_with_progress(path, options, Some(counter))?;
        let write: Arc<dyn WriteBackend> = Arc::new(backend);
        let backends = RepositoryBackends::new(write, None);
        // 关键修复：COS 写后端也要过 wrapper，否则取消 flag 永远不被读。
        Ok(crate::cancel_backend::wrap_write_backends(backends, flag))
    } else {
        // 非 opendal（含 rest: SFTP、本地裸路径）：backends() 内部已做 cancel 包裹，
        // 再套一层计数后端，使 rest: 写出字节也能累加到 counter，进度不再恒为 0。
        let backends = backends(repository_path, options, flag, cancel_id)?;
        Ok(crate::counting_backend::wrap_write_backends_with_counter(backends, counter))
    }
}