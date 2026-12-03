package com.gcsoftware.testapp.mongo

import com.mongodb.reactivestreams.client.MongoClients
import com.gcsoftware.mtm.db.managers.mongo.TenantAwareReactiveMongoFactory
import com.gcsoftware.mtm.tenant.InvalidTenantException
import com.gcsoftware.mtm.tenant.TenantContext
import com.gcsoftware.testapp.mongo.main.MainDocumentRepository
import com.gcsoftware.testapp.mongo.tenant.TenantDocumentRepository
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.mongodb.ReactiveMongoTransactionManager
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Um client só para todos os tenants, tenant id inválido e transações no banco do tenant.
 *
 * Transação no Mongo exige replica set: o Mongo de `MTM_TEST_MONGO_HOST`/`MTM_TEST_MONGO_PORT`
 * precisa ser um (na esteira, iniciado com `--replSet`).
 */
@SpringBootTest(classes = [MongoTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MongoClientAndTransactionsTest {

    @Autowired lateinit var mainRepository: MainDocumentRepository
    @Autowired lateinit var tenantRepository: TenantDocumentRepository
    @Autowired lateinit var tenantMongoFactory: TenantAwareReactiveMongoFactory

    private val mongoClient = MongoClients.create("mongodb://$HOST:$PORT")

    @BeforeEach
    fun cleanDatabases() {
        databases().forEach { Mono.from(mongoClient.getDatabase(it).drop()).block() }
        // Coleção criada antes: a transação grava numa coleção que já existe.
        databases().forEach { Mono.from(mongoClient.getDatabase(it).createCollection(COLLECTION)).block() }
    }

    @AfterAll
    fun dropDatabasesAndClose() {
        databases().forEach { Mono.from(mongoClient.getDatabase(it).drop()).block() }
        mongoClient.close()
    }

    @Test
    fun `every tenant is served by the same client, only the database changes`() {
        val databases = (1..30).map { n ->
            tenantMongoFactory.mongoDatabase.contextWrite(TenantContext.write("tenant$n")).block()!!.name
        }

        assertEquals((1..30).map { "$GLOBAL_DATABASE-tenant$it" }, databases)
        assertTrue(tenantMongoFactory.tenantLastAccess.keys.containsAll((1..30).map { "tenant$it" }))
    }

    @Test
    fun `an invalid tenant id never becomes a database`() {
        assertThrows<InvalidTenantException> {
            tenantRepository.save(TestDocument("x", "x")).contextWrite(TenantContext.write("t1/../admin")).block()
        }
    }

    @Test
    fun `a transaction on the tenant database rolls back`() {
        val operator = TransactionalOperator.create(ReactiveMongoTransactionManager(tenantMongoFactory))

        assertThrows<IllegalStateException> {
            tenantRepository.save(TestDocument("rollback", "do tenant"))
                .then(Mono.error<Unit>(IllegalStateException("falha")))
                .`as`(operator::transactional)
                .contextWrite(TenantContext.write(TENANT))
                .block()
        }

        assertEquals(emptyList(), idsIn(TENANT_DATABASE))
        assertEquals(emptyList(), idsIn(GLOBAL_DATABASE))
    }

    @Test
    fun `a transaction on the tenant database commits there`() {
        val operator = TransactionalOperator.create(ReactiveMongoTransactionManager(tenantMongoFactory))

        tenantRepository.save(TestDocument("commit", "do tenant"))
            .`as`(operator::transactional)
            .contextWrite(TenantContext.write(TENANT))
            .block()

        assertEquals(listOf("commit"), idsIn(TENANT_DATABASE))
        assertEquals(emptyList(), idsIn(GLOBAL_DATABASE))
    }

    @Test
    fun `a transaction on the global database rolls back`() {
        val operator = TransactionalOperator.create(ReactiveMongoTransactionManager(tenantMongoFactory.globalDatabaseFactory))

        assertThrows<IllegalStateException> {
            mainRepository.save(TestDocument("rollback", "global"))
                .then(Mono.error<Unit>(IllegalStateException("falha")))
                .`as`(operator::transactional)
                .contextWrite(TenantContext.write(TENANT))
                .block()
        }

        assertEquals(emptyList(), idsIn(GLOBAL_DATABASE))
    }

    private fun idsIn(database: String): List<String> =
        Flux.from(mongoClient.getDatabase(database).getCollection(COLLECTION).find())
            .map { it.getString("_id") }
            .collectList()
            .block()
            .orEmpty()
            .sorted()

    private fun databases() = listOf(GLOBAL_DATABASE, TENANT_DATABASE)

    companion object {
        private val HOST = System.getenv("MTM_TEST_MONGO_HOST") ?: "localhost"
        private val PORT = System.getenv("MTM_TEST_MONGO_PORT") ?: "27017"

        private const val COLLECTION = "test_documents"
        private val GLOBAL_DATABASE = "mtm_tx_" + UUID.randomUUID().toString().take(8)
        private const val TENANT = "t1"
        private val TENANT_DATABASE = "$GLOBAL_DATABASE-$TENANT"

        @JvmStatic
        @DynamicPropertySource
        fun mtmProperties(registry: DynamicPropertyRegistry) {
            registry.add("spring.autoconfigure.exclude") {
                "org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration," +
                    "org.springframework.boot.data.r2dbc.autoconfigure.DataR2dbcAutoConfiguration," +
                    "org.springframework.boot.data.r2dbc.autoconfigure.DataR2dbcRepositoriesAutoConfiguration," +
                    "org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration"
            }
            registry.add("spring.mongodb.uri") { "mongodb://$HOST:$PORT/$GLOBAL_DATABASE" }
            registry.add("mtm.data-source.type") { "MONGO" }
            registry.add("mtm.data-source.host") { HOST }
            registry.add("mtm.data-source.port") { PORT }
            registry.add("mtm.data-source.database") { GLOBAL_DATABASE }
            registry.add("mtm.data-source.max-pool-size") { "10" }
            registry.add("mtm.repositories.main[0]") { "com.gcsoftware.testapp.mongo.main" }
            registry.add("mtm.repositories.tenant[0]") { "com.gcsoftware.testapp.mongo.tenant" }
        }
    }
}
