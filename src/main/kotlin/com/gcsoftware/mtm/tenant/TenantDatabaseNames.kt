package com.gcsoftware.mtm.tenant

/**
 * Nome do banco de um tenant: `<database>-<tenantId>`.
 *
 * O tenant id costuma vir de fora (cabeçalho, token). Sem validar, qualquer valor viraria um
 * banco novo — e, no R2DBC, um pool novo de conexões. Por isso só letras, números, `-` e `_`,
 * e o nome final cabe no limite do Postgres (63 bytes), que também serve ao Mongo (64).
 */
object TenantDatabaseNames {

    const val MAX_LENGTH = 63

    private val VALID_TENANT_ID = Regex("^[A-Za-z0-9_-]+$")

    fun of(database: String, tenantId: String): String {
        if (!VALID_TENANT_ID.matches(tenantId)) {
            throw InvalidTenantException("Tenant id inválido: só letras, números, '-' e '_' são aceitos.")
        }
        val name = "$database-$tenantId"
        if (name.length > MAX_LENGTH) {
            throw InvalidTenantException("Nome de banco do tenant passa de $MAX_LENGTH caracteres.")
        }
        return name
    }
}

/** Tenant id que não pode virar nome de banco. */
class InvalidTenantException(message: String) : IllegalArgumentException(message)
