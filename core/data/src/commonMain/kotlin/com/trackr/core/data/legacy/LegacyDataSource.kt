package com.trackr.core.data.legacy

import com.trackr.core.model.EngineMode

/**
 * 旧版本的数据源配置（`engine_mode`、聚合优先级 `aggregated_source_priority`）读出时的换算。
 *
 * 旧引擎模式统一落成 [EngineMode.CUSTOM]；从未存过时返回 null，由仓库使用默认值。
 * 实时数据源由当前的服务地址配置决定。
 *
 * 新存储导入（`LegacySettingsMigration`）和旧存储读取（USE_NEW_STORE 关时的 `SharedPrefsTransitStore`）都走这里，
 * 两边读出来的数据源一样。
 */
object LegacyDataSource {
    /** 返回 [EngineMode] 的名字；返回 null 表示没有旧配置 */
    fun resolve(engineMode: String?, aggregatedPriority: String?): String? =
        if (engineMode == null && aggregatedPriority == null) null else EngineMode.CUSTOM.name
}
