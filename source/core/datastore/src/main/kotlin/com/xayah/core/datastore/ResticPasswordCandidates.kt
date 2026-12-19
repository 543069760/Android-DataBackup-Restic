package com.xayah.core.datastore

/** 旧版本写入的默认仓库密码，仅用于兼容历史仓库，不再作为新仓库的默认值。 */
const val LEGACY_DEFAULT_RESTIC_PASSWORD = "databackup_default"

/**
 * 未登记 OTG 仓库自动发现时依次尝试的密码候选。
 *
 * 已登记密码优先；其次是历史默认密码；最后尝试真正的空密码（无密码仓库）。
 * 已登记的空串是合法的「无密码」值，不能和「没有登记值（null）」混为一谈：
 * 前者排在最前，后者跳过，最后由 distinct 去重且保持顺序。
 */
fun resticOtgPasswordCandidates(savedPassword: String?): List<String> =
    listOfNotNull(savedPassword, LEGACY_DEFAULT_RESTIC_PASSWORD, "").distinct()
