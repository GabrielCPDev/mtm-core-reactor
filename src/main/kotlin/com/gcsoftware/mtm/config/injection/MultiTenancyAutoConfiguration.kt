package com.gcsoftware.mtm.config.injection

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.KotlinModule
import com.gcsoftware.mtm.config.props.MultiTenancyProperties
import com.gcsoftware.mtm.db.managers.mongo.MongoMultiTenancyConfiguration
import com.gcsoftware.mtm.db.managers.postgres.R2dbcMultiTenancyConfiguration
import com.gcsoftware.mtm.db.metrics.MtMInspector
import com.gcsoftware.mtm.db.metrics.TenantResourceReporter
import com.gcsoftware.mtm.web.MtMDiagnosticsController
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveAutoConfiguration
import org.springframework.boot.data.mongodb.autoconfigure.DataMongoReactiveRepositoriesAutoConfiguration
import org.springframework.boot.data.r2dbc.autoconfigure.DataR2dbcAutoConfiguration
import org.springframework.boot.data.r2dbc.autoconfigure.DataR2dbcRepositoriesAutoConfiguration
import org.springframework.boot.r2dbc.autoconfigure.R2dbcAutoConfiguration
import org.springframework.boot.r2dbc.autoconfigure.R2dbcTransactionManagerAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import

/**
 * Multi-tenancy reativo. Conforme `mtm.data-source.type`, liga o Mongo
 * ([MongoMultiTenancyConfiguration]) ou o R2DBC ([R2dbcMultiTenancyConfiguration]), cada um
 * com os escopos de repositório `main` (banco global fixo) e `tenant` (banco do tenant do
 * contexto).
 *
 * Roda ANTES das auto-configurações de dados do Spring Boot: assim os templates, a conexão e
 * os repositórios daqui valem e os do Boot recuam (`@ConditionalOnMissingBean`).
 *
 * Os drivers não vêm com a lib: a aplicação traz o starter do banco que usa
 * (`spring-boot-starter-data-r2dbc` + driver, ou `spring-boot-starter-data-mongodb-reactive`).
 * Assim uma aplicação Mongo não sobe o R2DBC do Boot, e vice-versa.
 */
@AutoConfiguration(
    before = [
        R2dbcAutoConfiguration::class,
        R2dbcTransactionManagerAutoConfiguration::class,
        DataR2dbcAutoConfiguration::class,
        DataR2dbcRepositoriesAutoConfiguration::class,
        DataMongoReactiveAutoConfiguration::class,
        DataMongoReactiveRepositoriesAutoConfiguration::class,
    ],
)
@EnableConfigurationProperties(MultiTenancyProperties::class)
@Import(MongoMultiTenancyConfiguration::class, R2dbcMultiTenancyConfiguration::class)
class MultiTenancyAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    fun objectMapper(): ObjectMapper = ObjectMapper().apply {
        registerModule(KotlinModule.Builder().build())
        findAndRegisterModules()
    }

    @Bean
    @ConditionalOnMissingBean
    fun mtmInspector(
        reporters: ObjectProvider<TenantResourceReporter>,
        properties: MultiTenancyProperties,
    ): MtMInspector = MtMInspector(reporters.orderedStream().toList(), properties)

    /**
     * `GET /mtm/diagnostics/status` lista os tenants em uso. Desligado por padrão: só com
     * `mtm.diagnostics.enabled=true`, e a aplicação deve protegê-lo.
     */
    @Bean
    @ConditionalOnProperty(prefix = "mtm.diagnostics", name = ["enabled"], havingValue = "true")
    fun mtmDiagnosticsController(inspector: MtMInspector): MtMDiagnosticsController =
        MtMDiagnosticsController(inspector)
}
