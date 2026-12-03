package com.gcsoftware.mtm.db.metrics

import com.gcsoftware.mtm.config.props.MultiTenancyProperties
import com.gcsoftware.mtm.models.MtMResourceReport
import com.gcsoftware.mtm.models.MtMStatusResponse
import com.gcsoftware.mtm.models.MtMTenantDetail
import java.time.Instant

/**
 * Tenants em uso num banco. Cada banco ligado (R2DBC ou Mongo) registra o seu; assim o
 * [MtMInspector] não depende das classes de um banco que a aplicação nem tem.
 */
fun interface TenantResourceReporter {
    fun report(now: Long): MtMResourceReport
}

/** Retrato dos tenants em uso, de todos os bancos ligados. */
class MtMInspector(
    private val reporters: List<TenantResourceReporter>,
    private val props: MultiTenancyProperties,
) {

    companion object {
        const val RESOURCE_SQL = "SQL_R2DBC"
        const val RESOURCE_MONGO = "NOSQL_MONGO"

        fun report(type: String, lastAccessByTenant: Map<String, Long>, now: Long) =
            MtMResourceReport(
                type = type,
                activeTenants = lastAccessByTenant.size,
                details = lastAccessByTenant.map { (tenantId, lastAccess) ->
                    MtMTenantDetail(
                        tenantId = tenantId,
                        idleMs = now - lastAccess,
                        lastAccess = Instant.ofEpochMilli(lastAccess),
                    )
                },
            )
    }

    fun getStatus(): MtMStatusResponse {
        val now = System.currentTimeMillis()
        return MtMStatusResponse(
            engine = props.dataSource.type.name,
            reports = reporters.map { it.report(now) },
        )
    }
}
