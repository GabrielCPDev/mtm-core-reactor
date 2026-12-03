package com.gcsoftware.mtm.db.managers.postgres

import com.gcsoftware.mtm.config.props.MultiTenancyProperties
import com.gcsoftware.mtm.db.managers.CachedDbResource
import com.gcsoftware.mtm.tenant.DataSourceType
import com.gcsoftware.mtm.tenant.TenantContext
import com.gcsoftware.mtm.tenant.TenantDatabaseNames
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.ConnectionFactoryOptions
import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import reactor.core.Disposable
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Conexão R2DBC que escolhe o banco pelo tenant do contexto: `<database>-<tenant>`; sem
 * tenant, o banco global.
 *
 * Cada tenant ativo tem um pool próprio (a conexão do Postgres é presa a um banco). Para o
 * número de conexões não crescer com o número de tenants:
 * - no máximo `max-tenant-pools` pools de tenant; para abrir mais um, o menos usado que esteja
 *   ocioso é fechado; se todos estiverem em uso, a requisição falha com
 *   [TenantCapacityExceededException] em vez de estourar o `max_connections` do banco;
 * - pool sem uso há `idle-timeout` é fechado por uma limpeza própria, que não depende de
 *   `@EnableScheduling` na aplicação;
 * - pool em uso nunca é fechado, e uma requisição que pegou um pool no instante em que ele
 *   foi fechado tenta de novo num pool novo.
 */
class TenantAwareR2dbcConnectionFactory(
    properties: MultiTenancyProperties
) : ConnectionFactory {

    private val log = LoggerFactory.getLogger(javaClass)

    private val dataSource = properties.dataSource
    private val baseDatabase = dataSource.database

    private val pools = ConcurrentHashMap<String, CachedDbResource<ConnectionPool>>()
    private val creationLock = Any()

    /** Pools de tenant abertos agora (diagnóstico). */
    val activePools: Map<String, CachedDbResource<ConnectionPool>>
        get() = pools

    private val globalPoolHolder = lazy {
        log.info("Creating GLOBAL R2DBC pool")
        createPool(baseDatabase, dataSource.maxPoolSize)
    }
    private val globalPool: ConnectionPool by globalPoolHolder

    /**
     * O pool do banco GLOBAL, fixo: não olha o tenant do contexto. É a base do template e do
     * gerenciador de transação dos repositórios `main`.
     */
    val globalConnectionFactory: ConnectionFactory
        get() = globalPool

    private val cleanupScheduler = Schedulers.newSingle("mtm-r2dbc-pool-cleanup", true)
    private val cleanupTask: Disposable = cleanupScheduler.schedulePeriodically(
        { evictIdlePools() },
        dataSource.cleanupInterval.toMillis(),
        dataSource.cleanupInterval.toMillis(),
        TimeUnit.MILLISECONDS,
    )

    override fun create(): Mono<Connection> =
        Mono.deferContextual { context ->
            val tenantId = TenantContext.read(context)
            if (tenantId.isNullOrBlank()) {
                log.debug("Using GLOBAL R2DBC connection")
                Mono.from(globalPool.create())
            } else {
                acquire(tenantId, retryIfDisposed = true)
            }
        }

    override fun getMetadata(): ConnectionFactoryMetadata = globalPool.metadata

    private fun acquire(tenantId: String, retryIfDisposed: Boolean): Mono<Connection> {
        val pool = tenantPool(tenantId)
        return Mono.from(pool.create())
            .onErrorResume({ retryIfDisposed && pool.isDisposed }) { acquire(tenantId, retryIfDisposed = false) }
    }

    private fun tenantPool(tenantId: String): ConnectionPool {
        pools[tenantId]?.let { cached ->
            if (!cached.resource.isDisposed) {
                cached.touch()
                return cached.resource
            }
        }

        val database = TenantDatabaseNames.of(baseDatabase, tenantId)

        synchronized(creationLock) {
            pools[tenantId]?.let { cached ->
                if (!cached.resource.isDisposed) {
                    cached.touch()
                    return cached.resource
                }
                pools.remove(tenantId, cached)
            }

            if (pools.size >= dataSource.maxTenantPools && !evictLeastRecentlyUsedIdlePool()) {
                throw TenantCapacityExceededException(dataSource.maxTenantPools)
            }

            log.info("Creating R2DBC pool for tenant {}", tenantId)
            val created = CachedDbResource(createPool(database, dataSource.tenantMaxPoolSize))
            pools[tenantId] = created
            return created.resource
        }
    }

    /** Fecha o pool de tenant ocioso usado há mais tempo. `false` se todos estão em uso. */
    private fun evictLeastRecentlyUsedIdlePool(): Boolean {
        val victim = pools.entries
            .filter { isIdle(it.value.resource) }
            .minByOrNull { it.value.lastAccess }
            ?: return false
        return evict(victim.key, victim.value, "capacity")
    }

    /** Fecha os pools de tenant sem uso há mais de `idle-timeout`. Roda sozinho, periodicamente. */
    fun evictIdlePools() {
        try {
            val idleMillis = dataSource.idleTimeout.toMillis()
            pools.forEach { (tenantId, cached) ->
                if (cached.isExpired(idleMillis) && isIdle(cached.resource)) {
                    evict(tenantId, cached, "idle")
                }
            }
        } catch (e: Exception) {
            log.warn("R2DBC pool cleanup failed", e)
        }
    }

    private fun isIdle(pool: ConnectionPool): Boolean =
        pool.metrics
            .map { it.acquiredSize() == 0 && it.pendingAcquireSize() == 0 }
            .orElse(true)

    private fun evict(tenantId: String, cached: CachedDbResource<ConnectionPool>, reason: String): Boolean {
        if (!pools.remove(tenantId, cached)) return false
        log.debug("Closing R2DBC pool tenant={} reason={}", tenantId, reason)
        // Nunca bloqueia: a remoção pode acontecer na thread de uma requisição.
        cached.resource.disposeLater().subscribe(
            null,
            { log.warn("Error closing R2DBC pool tenant={}", tenantId, it) },
        )
        return true
    }

    private fun createPool(database: String, maxSize: Int): ConnectionPool {
        val driver = when (dataSource.type) {
            DataSourceType.POSTGRES -> "postgresql"
            DataSourceType.MYSQL -> "mysql"
            else -> error("Invalid R2DBC type for SQL")
        }

        val options = ConnectionFactoryOptions.builder()
            .option(ConnectionFactoryOptions.DRIVER, driver)
            .option(ConnectionFactoryOptions.HOST, dataSource.host)
            .option(ConnectionFactoryOptions.PORT, dataSource.port)
            .option(ConnectionFactoryOptions.DATABASE, database)
            .option(ConnectionFactoryOptions.USER, dataSource.username)
            .option(ConnectionFactoryOptions.PASSWORD, dataSource.password)
            .build()

        val poolConfig = ConnectionPoolConfiguration.builder(ConnectionFactories.get(options))
            .maxSize(maxSize)
            // Conexão só abre quando é pedida: tenant que aparece uma vez não segura conexões.
            .initialSize(0)
            .maxIdleTime(dataSource.idleTimeout.coerceAtMost(Duration.ofMinutes(30)))
            .build()

        return ConnectionPool(poolConfig)
    }

    @PreDestroy
    fun shutdown() {
        log.info("Shutting down TenantAwareR2dbcConnectionFactory")
        cleanupTask.dispose()
        cleanupScheduler.dispose()
        pools.forEach { (tenantId, cached) ->
            try {
                cached.resource.dispose()
            } catch (e: Exception) {
                log.warn("Error closing R2DBC pool tenant={}", tenantId, e)
            }
        }
        pools.clear()
        if (globalPoolHolder.isInitialized()) globalPool.dispose()
    }
}

/** Todos os pools de tenant permitidos (`max-tenant-pools`) estão em uso. */
class TenantCapacityExceededException(maxTenantPools: Int) :
    IllegalStateException("Limite de $maxTenantPools pools de tenant em uso atingido (mtm.data-source.max-tenant-pools).")
