use std::collections::HashMap;

use jni::EnvUnowned;
use jni::errors::ThrowRuntimeExAndDefault;
use jni::objects::{JObject, JObjectArray, JString};
use jni::signature::{Primitive, ReturnType};
use jni::sys::{jboolean, jint, jlong};
use jni::{JValue, jni_sig, jni_str};

use crate::error::NativeError;
use crate::jni_progress::JniProgressCallback;
use crate::repository::{
    check_repository, create_snapshot, create_snapshot_from_fd_with_progress,
    create_snapshot_with_progress, forget_snapshot, get_version, init_repository,
    list_snapshots_db, prune_repository, repository_config_id, repository_exists,
    restore_snapshot, restore_snapshot_with_progress, restore_snapshots_batch,
    set_extra_verify, set_snapshot_note, validate_repository,
};
use crate::opendal_ops::{opendal_create_dir, opendal_list};

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeInitPlatformVerifier<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    context: JObject<'local>,
) {
    unowned_env
        .with_env(|env| rustls_platform_verifier::android::init_with_env(env, context))
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeInitLogger<'local>(
    _unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
) {
    android_logger::init_once(
        android_logger::Config::default().with_max_level(log::LevelFilter::Info),
    );
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeGetVersion<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let version = get_version().map_err(NativeError::from)?;
            env.new_string(version).map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeInitRepository<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            init_repository(&repository_path.to_string(), &password.to_string(), &options)
                .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// 对既有仓库热改 config 中的 extra_verify 标志。
/// 返回值：true = 配置确有变化并已落盘；false = 无变化（幂等）。
/// 注意 apply_config 不更新已打开的 dbe，新设置在下一次 open 时生效。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeSetExtraVerify<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    enabled: jboolean,
) -> jboolean {
    unowned_env
        .with_env(|env| -> Result<jboolean, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            set_extra_verify(
                &repository_path.to_string(),
                &password.to_string(),
                &options,
                // 本仓库用的 jni 版本里 jboolean 就是 bool 的别名（同 prune 的 instant_delete），
                // 不能写 `enabled != 0`。
                enabled,
            )
            .map(jboolean::from)
            .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeRepositoryExists<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) -> jboolean {
    unowned_env
        .with_env(|env| -> Result<jboolean, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            repository_exists(&repository_path.to_string(), &options)
                .map(jboolean::from)
                .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeRepositoryConfigId<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let id = repository_config_id(&repository_path.to_string(), &options)
                .map_err(NativeError::from)?;
            // None -> ""，Kotlin 侧用 takeIf { isNotEmpty() } 还原为 null
            env.new_string(id.unwrap_or_default())
                .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeValidateRepository<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            validate_repository(&repository_path.to_string(), &password.to_string(), &options)
                .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeCreateSnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    source_paths: JObjectArray<'local, JString<'local>>,
    tags: JObjectArray<'local, JString<'local>>,
    callback: JObject<'local>,
    cancel_id: jlong,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let source_paths = string_array_to_vec(env, &source_paths)?;
            let tags = string_array_to_vec(env, &tags)?;
            let repository_path = repository_path.to_string();
            let password = password.to_string();
            let snapshot_id = if callback.as_raw().is_null() {
                create_snapshot(
                    &repository_path,
                    &password,
                    &source_paths,
                    &tags,
                    &options,
                    cancel_id,
                )
                .map_err(NativeError::from)?
            } else {
                let vm = env.get_java_vm()?;
                let callback = env.new_global_ref(&callback)?;
                let callback = JniProgressCallback::new(env, vm, callback)?;
                create_snapshot_with_progress(
                    &repository_path,
                    &password,
                    &source_paths,
                    &tags,
                    &options,
                    callback,
                    cancel_id,
                )
                .map_err(NativeError::from)?
            };

            env.new_string(snapshot_id).map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeCreateSnapshotFromFd<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    fd: jint,
    filename: JString<'local>,
    tags: JObjectArray<'local, JString<'local>>,
    callback: JObject<'local>,
    cancel_id: jlong,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let tags = string_array_to_vec(env, &tags)?;
            let repository_path = repository_path.to_string();
            let password = password.to_string();
            let filename = filename.to_string();
            if callback.as_raw().is_null() {
                            return Err(NativeError::from("callback must not be null for fd snapshot"));
                        }
            let vm = env.get_java_vm()?;
            let callback = env.new_global_ref(&callback)?;
            let callback = JniProgressCallback::new(env, vm, callback)?;
            let out = create_snapshot_from_fd_with_progress(
                &repository_path, &password, fd as i32, &filename, &tags, &options,
                callback, cancel_id,
            ).map_err(NativeError::from)?;
            env.new_string(out).map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeCancelBackup<'local>(
    _unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    cancel_id: jlong,
) {
    log::info!("[RusticCancel] jni nativeCancelBackup id={cancel_id}");
    crate::cancel::signal(cancel_id);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeRestoreSnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    snapshot_id: JString<'local>,
    destination_path: JString<'local>,
    include_glob: JString<'local>,
    callback: JObject<'local>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let repository_path = repository_path.to_string();
            let password = password.to_string();
            let snapshot_id = snapshot_id.to_string();
            let destination_path = destination_path.to_string();

            // 空字符串视为「不过滤」(None);非空则作为 include glob(!前缀语义在 native 侧处理)
            let include_glob_owned = include_glob.to_string();
            let include_glob = if include_glob_owned.is_empty() {
                None
            } else {
                Some(include_glob_owned.as_str())
            };

            if callback.as_raw().is_null() {
                // 无回调:走带 glob 的进度版但用 noop 回调,或退回旧的无统计版本。
                // 这里退回旧版(不回传 plan 统计),保持与无进度调用方兼容。
                restore_snapshot(
                    &repository_path,
                    &password,
                    &snapshot_id,
                    &destination_path,
                    &options,
                )
                .map_err(NativeError::from)?;
            } else {
                let vm = env.get_java_vm()?;
                let progress_callback = env.new_global_ref(&callback)?;
                let progress_callback = JniProgressCallback::new(env, vm, progress_callback)?;

                let stats = restore_snapshot_with_progress(
                    &repository_path,
                    &password,
                    &snapshot_id,
                    &destination_path,
                    &options,
                    include_glob,
                    progress_callback,
                )
                .map_err(NativeError::from)?;

                // 规划阶段统计一次性回传:ICallback.onRestorePlan(long,long,long,long)
                let callback_class = env.get_object_class(&callback)?;
                let on_restore_plan = env.get_method_id(
                    &callback_class,
                    jni_str!("onRestorePlan"),
                    jni_sig!("(JJJJ)V"),
                )?;
                let args = [
                    JValue::Long(stats.files_total as i64).as_jni(),
                    JValue::Long(stats.bytes_total as i64).as_jni(),
                    JValue::Long(stats.files_skipped as i64).as_jni(),
                    JValue::Long(stats.bytes_skipped as i64).as_jni(),
                ];
                // SAFETY: onRestorePlan 以精确签名 (JJJJ)V 解析,类型与实参一致。
                unsafe {
                    env.call_method_unchecked(
                        &callback,
                        on_restore_plan,
                        ReturnType::Primitive(Primitive::Void),
                        &args,
                    )?;
                }
            }

            Ok(())
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

/// 批量解快照：一次 open_repository 后解 N 个快照，返回 JSON 布尔数组字符串，
/// 例如 `[true,false,true]`，与入参三个数组按下标一一对应。
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeRestoreSnapshotsBatch<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    snapshot_ids: JObjectArray<'local, JString<'local>>,
    destination_paths: JObjectArray<'local, JString<'local>>,
    include_globs: JObjectArray<'local, JString<'local>>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let ids = string_array_to_vec(env, &snapshot_ids)?;
            let dsts = string_array_to_vec(env, &destination_paths)?;
            let globs = string_array_to_vec(env, &include_globs)?;

            if ids.len() != dsts.len() || ids.len() != globs.len() {
                return Err(NativeError::from(format!(
                    "batch restore: array length mismatch ids={} dsts={} globs={}",
                    ids.len(),
                    dsts.len(),
                    globs.len()
                )));
            }

            // 空字符串视为「不过滤」(None)，非空则作为 include glob。
            let items: Vec<(String, String, Option<String>)> = ids
                .into_iter()
                .zip(dsts)
                .zip(globs)
                .map(|((id, dst), glob)| {
                    let g = if glob.is_empty() { None } else { Some(glob) };
                    (id, dst, g)
                })
                .collect();

            let results = restore_snapshots_batch(
                &repository_path.to_string(),
                &password.to_string(),
                &items,
                &options,
            )
            .map_err(NativeError::from)?;

            let json = format!(
                "[{}]",
                results
                    .iter()
                    .map(|b| b.to_string())
                    .collect::<Vec<_>>()
                    .join(",")
            );
            env.new_string(json).map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeCheckRepository<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            check_repository(&repository_path.to_string(), &password.to_string(), &options)
                .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeForgetSnapshot<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    snapshot_id: JString<'local>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            forget_snapshot(
                &repository_path.to_string(),
                &password.to_string(),
                &options,
                &snapshot_id.to_string(),
            )
            .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeSetSnapshotNote<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    snapshot_id: JString<'local>,
    note: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let out = set_snapshot_note(
                &repository_path.to_string(),
                &password.to_string(),
                &options,
                &snapshot_id.to_string(),
                &note.to_string(),
            )
            .map_err(NativeError::from)?;
            env.new_string(out).map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativePruneRepository<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    max_unused: JString<'local>,
    instant_delete: jboolean,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            prune_repository(
                &repository_path.to_string(),
                &password.to_string(),
                &options,
                &max_unused.to_string(),
                instant_delete,
            )
            .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeListSnapshotsDb<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    repository_path: JString<'local>,
    password: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
    db_path: JString<'local>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            list_snapshots_db(
                &repository_path.to_string(),
                &password.to_string(),
                &options,
                &db_path.to_string(),
            )
            .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeOpendalList<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    scheme: JString<'local>,
    path: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> Result<JString<'local>, NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            let entries = opendal_list(&scheme.to_string(), &options, &path.to_string())
                .map_err(NativeError::from)?;

            // 序列化：每行一个条目，\n 分隔
            //   目录: d:<name>
            //   文件: f:<name>:<mtimeEpoch>
            // name 中的 '\n' 会破坏行分隔，这里替换为空格做兜底（见下方说明）
            let serialized = entries
                .iter()
                .map(|entry| {
                    let name = entry.name.replace('\n', " ");
                    if entry.is_dir {
                        format!("d:{name}")
                    } else {
                        format!("f:{name}:{}", entry.mtime)
                    }
                })
                .collect::<Vec<_>>()
                .join("\n");

            env.new_string(serialized).map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_xayah_libnative_Rustic_nativeOpendalCreateDir<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _this: JObject<'local>,
    scheme: JString<'local>,
    path: JString<'local>,
    option_keys: JObjectArray<'local, JString<'local>>,
    option_values: JObjectArray<'local, JString<'local>>,
) {
    unowned_env
        .with_env(|env| -> Result<(), NativeError> {
            let options = string_arrays_to_map(env, &option_keys, &option_values)?;
            opendal_create_dir(&scheme.to_string(), &options, &path.to_string())
                .map_err(NativeError::from)
        })
        .resolve::<ThrowRuntimeExAndDefault>()
}

fn string_array_to_vec<'local>(
    env: &mut jni::Env<'local>,
    array: &JObjectArray<'local, JString<'local>>,
) -> Result<Vec<String>, NativeError> {
    (0..array.len(env)?)
        .map(|index| {
            let value: JString<'local> = array.get_element(env, index)?;
            Ok(value.to_string())
        })
        .collect()
}

fn string_arrays_to_map<'local>(
    env: &mut jni::Env<'local>,
    keys: &JObjectArray<'local, JString<'local>>,
    values: &JObjectArray<'local, JString<'local>>,
) -> Result<HashMap<String, String>, NativeError> {
    let keys = string_array_to_vec(env, keys)?;
    let values = string_array_to_vec(env, values)?;
    Ok(keys.into_iter().zip(values).collect())
}