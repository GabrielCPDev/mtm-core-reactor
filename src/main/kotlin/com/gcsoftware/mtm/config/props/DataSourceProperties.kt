package com.gcsoftware.mtm.config.props

import com.gcsoftware.mtm.tenant.DataSourceType
import java.time.Duration

/**
 * `mtm.data-source.*`.
 *
 * Conexões:
 * - Mongo: UM client para todos os tenants, com até [maxPoolSize] conexões.
 * - R2DBC: o pool do banco global tem até [maxPoolSize] conexões; cada tenant ativo tem um
 *   pool próprio de até [tenantMaxPoolSize], e existem no máximo [maxTenantPools] pools de
 *   tenant ao mesmo tempo. Teto de conexões no banco:
 *   `maxPoolSize + maxTenantPools * tenantMaxPoolSize`.
 *   Pool de tenant sem uso há [idleTimeout] é fechado (verificação a cada [cleanupInterval]).
 */
data class DataSourceProperties(
    var type: DataSourceType,
    var host: String,
    var port: Int,
    var username: String = "",
    var password: String = "",
    var database: String,
    var maxPoolSize: Int,
    var tenantMaxPoolSize: Int = 5,
    var maxTenantPools: Int = 20,
    var idleTimeout: Duration = Duration.ofMinutes(30),
    var cleanupInterval: Duration = Duration.ofMinutes(1),
)
