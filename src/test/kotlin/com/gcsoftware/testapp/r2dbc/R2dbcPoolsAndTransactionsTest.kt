package com.gcsoftware.testapp.r2dbc

import com.gcsoftware.mtm.db.managers.postgres.R2DBC_MAIN_TRANSACTION_MANAGER
import com.gcsoftware.mtm.db.managers.postgres.TenantAwareR2dbcConnectionFactory
import com.gcsoftware.mtm.db.managers.postgres.TenantCapacityExceededException
import com.gcsoftware.mtm.tenant.InvalidTenantException
import com.gcsoftware.mtm.tenant.TenantContext
import com.gcsoftware.testapp.r2dbc.main.MainRowRepository
import com.gcsoftware.testapp.r2dbc.tenant.TenantRowRepository
import io.r2dbc.spi.Connection
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.ReactiveTransactionManager
import org.springframework.transaction.reactive.TransactionalOperator
import reactor.core.publisher.Mono
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Teto de pools de tenant, limpeza de pool ocioso sem `@EnableScheduling`, tenant id inválido
 * e transações nos dois bancos, contra um Postgres de verdade (embutido).
 *
 * `max-tenant-pools = 2`: o terceiro tenant força o fechamento de um pool.
 */
@SpringBootTest(classes = [R2dbcTestApplication::class], webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class R2dbcPoolsAndTransactionsTest {

    @Autowired lateinit var factory: TenantAwareR2dbcConnectionFactory
    @Autowired lateinit var mainRepository: MainRowRepository
    @Autowired lateinit var tenantRepository: TenantRowRepository
    @Autowired lateinit var tenantTransactionManager: ReactiveTransactionManager
    @Autowired @Qualifier(R2DBC_MAIN_TRANSACTION_MANAGER) lateinit var mainTransactionManager: ReactiveTransactionManager

    @BeforeEach
    fun cleanTables() {
        DATABASES.forEach { execute(it, "TRUNCATE test_rows") }
    }

    @AfterAll
    fun stopPostgres() {
        postgres.close()
    }

    @Test
    fun `a third tenant closes the least recently used idle pool`() {
        listOf("t1", "t2", "t3").forEach { tenant ->
            tenantRepository.save(TestRow(description = tenant)).contextWrite(TenantContext.write(tenant)).block()
        }

        assertEquals(setOf("t2", "t3"), factory.activePools.keys)
        assertEquals(listOf("t1"), descriptionsIn(database("t1")))
        assertEquals(listOf("t3"), descriptionsIn(database("t3")))
    }

    @Test
    fun `a closed pool is opened again when its tenant comes back`() {
        listOf("t1", "t2", "t3", "t1").forEach { tenant ->
            tenantRepository.save(TestRow(description = tenant)).contextWrite(TenantContext.write(tenant)).block()
        }

        assertEquals(listOf("t1", "t1"), descriptionsIn(database("t1")))
        assertEquals(setOf("t3", "t1"), factory.activePools.keys)
    }

    @Test
    fun `when every tenant pool is in use a new tenant fails instead of opening more connections`() {
        val held = listOf("t1", "t2").map { tenant -> connection(tenant) }
        try {
            val error = rootCauseOf {
                tenantRepository.save(TestRow(description = "t3")).contextWrite(TenantContext.write("t3")).block()
            }
            assertTrue(error is TenantCapacityExceededException, "esperava TenantCapacityExceededException, veio $error")
            assertTrue(error.message!!.contains("max-tenant-pools"))
            assertEquals(setOf("t1", "t2"), factory.activePools.keys)
        } finally {
            held.forEach { Mono.from(it.close()).block() }
        }

        tenantRepository.save(TestRow(description = "t3")).contextWrite(TenantContext.write("t3")).block()
        assertEquals(listOf("t3"), descriptionsIn(database("t3")))
    }

    @Test
    fun `idle pools are closed by the lib itself, without @EnableScheduling`() {
        tenantRepository.save(TestRow(description = "t1")).contextWrite(TenantContext.write("t1")).block()
        assertTrue("t1" in factory.activePools.keys)

        val deadline = System.currentTimeMillis() + 10_000
        while ("t1" in factory.activePools.keys && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
        }

        assertFalse("t1" in factory.activePools.keys)
    }

    @Test
    fun `an invalid tenant id never becomes a database nor a pool`() {
        val before = factory.activePools.keys.toSet()

        val error = rootCauseOf {
            tenantRepository.save(TestRow(description = "x")).contextWrite(TenantContext.write("t1; DROP")).block()
        }

        assertTrue(error is InvalidTenantException, "esperava InvalidTenantException, veio $error")

        assertEquals(before, factory.activePools.keys)
    }

    @Test
    fun `the default transaction manager rolls back the tenant database`() {
        val operator = TransactionalOperator.create(tenantTransactionManager)

        assertThrows<IllegalStateException> {
            tenantRepository.save(TestRow(description = "rollback"))
                .then(Mono.error<Unit>(IllegalStateException("falha")))
                .`as`(operator::transactional)
                .contextWrite(TenantContext.write("t1"))
                .block()
        }

        assertEquals(emptyList(), descriptionsIn(database("t1")))
    }

    @Test
    fun `the default transaction manager commits on the tenant database`() {
        val operator = TransactionalOperator.create(tenantTransactionManager)

        tenantRepository.save(TestRow(description = "commit"))
            .`as`(operator::transactional)
            .contextWrite(TenantContext.write("t2"))
            .block()

        assertEquals(listOf("commit"), descriptionsIn(database("t2")))
    }

    @Test
    fun `the main transaction manager rolls back the global database, even with a tenant in the context`() {
        val operator = TransactionalOperator.create(mainTransactionManager)

        assertThrows<IllegalStateException> {
            mainRepository.save(TestRow(description = "rollback"))
                .then(Mono.error<Unit>(IllegalStateException("falha")))
                .`as`(operator::transactional)
                .contextWrite(TenantContext.write("t1"))
                .block()
        }

        assertEquals(emptyList(), descriptionsIn(GLOBAL_DATABASE))
    }

    /** O Spring embrulha a falha ao obter conexão (`DataAccessResourceFailureException`): vale a causa. */
    private fun rootCauseOf(block: () -> Unit): Throwable {
        val thrown = assertThrows<Throwable> { block() }
        return generateSequence(thrown) { it.cause }.last()
    }

    private fun connection(tenant: String): Connection =
        Mono.from(factory.create()).contextWrite(TenantContext.write(tenant)).block()!!

    private fun descriptionsIn(database: String): List<String> =
        postgres.getDatabase("postgres", database).connection.use { connection ->
            connection.createStatement().executeQuery("SELECT description FROM test_rows ORDER BY id").use { rows ->
                generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
            }
        }

    companion object {
        private const val GLOBAL_DATABASE = "mtm_pools"
        private val TENANTS = listOf("t1", "t2", "t3")
        private fun database(tenant: String) = "$GLOBAL_DATABASE-$tenant"
        private val DATABASES = listOf(GLOBAL_DATABASE) + TENANTS.map { database(it) }

        private val postgres: EmbeddedPostgres = EmbeddedPostgres.start().also { postgres ->
            DATABASES.forEach { database -> execute(postgres, "postgres", "CREATE DATABASE \"$database\"") }
            DATABASES.forEach { database ->
                execute(postgres, database, "CREATE TABLE test_rows (id BIGSERIAL PRIMARY KEY, description TEXT NOT NULL)")
            }
        }

        private fun execute(database: String, sql: String) = execute(postgres, database, sql)

        private fun execute(postgres: EmbeddedPostgres, database: String, sql: String) {
            postgres.getDatabase("postgres", database).connection.use { connection ->
                connection.createStatement().use { it.execute(sql) }
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun mtmProperties(registry: DynamicPropertyRegistry) {
            registry.add("mtm.data-source.type") { "POSTGRES" }
            registry.add("mtm.data-source.host") { "localhost" }
            registry.add("mtm.data-source.port") { postgres.port }
            registry.add("mtm.data-source.username") { "postgres" }
            registry.add("mtm.data-source.password") { "postgres" }
            registry.add("mtm.data-source.database") { GLOBAL_DATABASE }
            registry.add("mtm.data-source.max-pool-size") { "3" }
            registry.add("mtm.data-source.tenant-max-pool-size") { "2" }
            registry.add("mtm.data-source.max-tenant-pools") { "2" }
            registry.add("mtm.data-source.idle-timeout") { "2s" }
            registry.add("mtm.data-source.cleanup-interval") { "300ms" }
            registry.add("mtm.repositories.main[0]") { "com.gcsoftware.testapp.r2dbc.main" }
            registry.add("mtm.repositories.tenant[0]") { "com.gcsoftware.testapp.r2dbc.tenant" }
        }
    }
}
