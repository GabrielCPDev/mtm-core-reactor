package com.gcsoftware.mtm.db.managers.mongo

import com.mongodb.ClientSessionOptions
import com.mongodb.ConnectionString
import com.mongodb.MongoClientSettings
import com.mongodb.reactivestreams.client.ClientSession
import com.mongodb.reactivestreams.client.MongoClient
import com.mongodb.reactivestreams.client.MongoClients
import com.mongodb.reactivestreams.client.MongoDatabase
import com.gcsoftware.mtm.config.props.DataSourceProperties
import com.gcsoftware.mtm.config.props.MultiTenancyProperties
import com.gcsoftware.mtm.tenant.TenantContext
import com.gcsoftware.mtm.tenant.TenantDatabaseNames
import jakarta.annotation.PreDestroy
import org.bson.codecs.configuration.CodecRegistry
import org.slf4j.LoggerFactory
import org.springframework.dao.support.PersistenceExceptionTranslator
import org.springframework.data.mongodb.ReactiveMongoDatabaseFactory
import org.springframework.data.mongodb.core.MongoExceptionTranslator
import org.springframework.data.mongodb.core.SimpleReactiveMongoDatabaseFactory
import reactor.core.publisher.Mono
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Banco Mongo escolhido pelo tenant do contexto: `<database>-<tenant>`; sem tenant, o global.
 *
 * UM client só, para todos os tenants: no Mongo o client não é preso a um banco, então trocar
 * de tenant é só trocar o banco. O pool do client tem até `max-pool-size` conexões, não
 * importa quantos tenants existam.
 *
 * Transações: uma sessão aberta por [getSession] vale para qualquer banco deste client, e
 * [withSession] devolve uma factory que liga a sessão ao banco do tenant.
 */
class TenantAwareReactiveMongoFactory(
    private val properties: MultiTenancyProperties
) : ReactiveMongoDatabaseFactory {

    private val log = LoggerFactory.getLogger(javaClass)

    private val defaultDb = properties.dataSource.database

    private val clientHolder = lazy { MongoClients.create(clientSettings(properties.dataSource)) }
    private val client: MongoClient by clientHolder

    private val lastAccessByTenant = ConcurrentHashMap<String, Long>()

    /** Tenants vistos e o último acesso de cada um (diagnóstico). */
    val tenantLastAccess: Map<String, Instant>
        get() = lastAccessByTenant.mapValues { Instant.ofEpochMilli(it.value) }

    /**
     * O banco GLOBAL, fixo: não olha o tenant do contexto. É a base do template dos
     * repositórios `main`.
     */
    val globalDatabaseFactory: ReactiveMongoDatabaseFactory by lazy {
        SimpleReactiveMongoDatabaseFactory(client, defaultDb)
    }

    override fun getMongoDatabase(): Mono<MongoDatabase> =
        resolveDatabaseName().map { client.getDatabase(it) }

    /** O banco pedido PELO NOME, explícito, independente do tenant do contexto. */
    override fun getMongoDatabase(dbName: String): Mono<MongoDatabase> =
        Mono.fromSupplier { client.getDatabase(dbName) }

    override fun getCodecRegistry(): CodecRegistry = globalDatabaseFactory.codecRegistry
    override fun getExceptionTranslator(): PersistenceExceptionTranslator = MongoExceptionTranslator()
    override fun getSession(options: ClientSessionOptions): Mono<ClientSession> = globalDatabaseFactory.getSession(options)
    override fun withSession(session: ClientSession): ReactiveMongoDatabaseFactory = SessionBoundFactory(session)

    /** Nome do banco do tenant do contexto; sem tenant, o global. */
    private fun resolveDatabaseName(): Mono<String> =
        Mono.deferContextual { context ->
            val tenantId = TenantContext.read(context)
            if (tenantId.isNullOrBlank()) {
                log.debug("Using GLOBAL Mongo database={}", defaultDb)
                Mono.just(defaultDb)
            } else {
                val name = TenantDatabaseNames.of(defaultDb, tenantId)
                lastAccessByTenant[tenantId] = System.currentTimeMillis()
                log.debug("Using tenant Mongo database={} tenant={}", name, tenantId)
                Mono.just(name)
            }
        }

    /**
     * A mesma escolha de banco, com a sessão da transação ligada. Usa a ligação de sessão do
     * próprio Spring Data ([SimpleReactiveMongoDatabaseFactory.withSession]) sobre o banco do
     * tenant.
     */
    private inner class SessionBoundFactory(private val session: ClientSession) : ReactiveMongoDatabaseFactory {

        override fun getMongoDatabase(): Mono<MongoDatabase> =
            resolveDatabaseName().flatMap { getMongoDatabase(it) }

        override fun getMongoDatabase(dbName: String): Mono<MongoDatabase> =
            SimpleReactiveMongoDatabaseFactory(client, dbName).withSession(session).mongoDatabase

        override fun getCodecRegistry(): CodecRegistry = this@TenantAwareReactiveMongoFactory.codecRegistry
        override fun getExceptionTranslator(): PersistenceExceptionTranslator =
            this@TenantAwareReactiveMongoFactory.exceptionTranslator

        override fun getSession(options: ClientSessionOptions): Mono<ClientSession> =
            this@TenantAwareReactiveMongoFactory.getSession(options)

        override fun withSession(session: ClientSession): ReactiveMongoDatabaseFactory =
            this@TenantAwareReactiveMongoFactory.withSession(session)

        override fun isTransactionActive(): Boolean = session.hasActiveTransaction()
    }

    @PreDestroy
    fun shutdown() {
        log.info("Shutting down TenantAwareReactiveMongoFactory")
        if (clientHolder.isInitialized()) client.close()
    }

    companion object {
        /** `mongodb://[user:senha@]host:porta`, com usuário e senha codificados para a URI. */
        internal fun connectionString(dataSource: DataSourceProperties): String {
            val credentials =
                if (dataSource.username.isNotBlank() && dataSource.password.isNotBlank()) {
                    "${encode(dataSource.username)}:${encode(dataSource.password)}@"
                } else {
                    ""
                }
            return "mongodb://$credentials${dataSource.host}:${dataSource.port}"
        }

        internal fun clientSettings(dataSource: DataSourceProperties): MongoClientSettings =
            MongoClientSettings.builder()
                .applyConnectionString(ConnectionString(connectionString(dataSource)))
                .applyToConnectionPoolSettings { it.maxSize(dataSource.maxPoolSize) }
                .build()

        private fun encode(value: String): String =
            URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
    }
}
