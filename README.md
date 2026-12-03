# MTM (Multi-Tenancy Manager) - Core Reactor

O **MTM Core Reactor** é uma biblioteca projetada para facilitar a implementação de arquiteturas multi-tenant (banco de dados por tenant) em aplicações **Spring WebFlux** utilizando **Kotlin**.

Este módulo abstrai a complexidade de roteamento dinâmico de conexões de banco de dados (R2DBC para SQL e Reactive Mongo para NoSQL), permitindo que você transforme qualquer projeto Spring Boot reativo em uma aplicação multi-tenant robusta, desde que siga os requisitos de compatibilidade.

## 🚀 Funcionalidades

*   **Segregação por Banco de Dados:** Cada tenant possui seu próprio banco de dados, garantindo isolamento total dos dados.
*   **Suporte a Spring WebFlux:** Totalmente integrado ao ecossistema reativo do Spring (Project Reactor).
*   **Roteamento Dinâmico:** Criação e cache de pools de conexão sob demanda baseados no `TenantContext`.
*   **Suporte a Múltiplos Bancos:**
    *   PostgreSQL (R2DBC)
    *   MySQL (R2DBC)
    *   MongoDB (Reactive Streams)
*   **Configuração Flexível:** Definição de pacotes de repositórios para dados globais, compartilhados e específicos de tenant.

## 📋 Compatibilidade

Para utilizar esta biblioteca, seu projeto deve atender aos seguintes requisitos mínimos:

| Tecnologia | Versão Mínima / Recomendada |
| :--- | :--- |
| **Java** | 21 |
| **Kotlin** | 2.2.21 |
| **Spring Boot** | 4.2.0 (Reactive Stack) |

## 📦 Instalação

> **Migrando da 1.x:** a 2.0.0 troca o pacote e a coordenada de `io.iggdrasil`/`io.igdrasil` para `com.gcsoftware`.
> Dependência: `com.gcsoftware.mtm:mtm-core-reactor:2.0.0`. Imports: `io.iggdrasil.mtm.*` → `com.gcsoftware.mtm.*` (ex.: `TenantContext`). As propriedades `mtm.*` não mudam, e a aplicação passa a declarar o starter do próprio banco (abaixo).

Adicione a dependência ao seu `build.gradle.kts`:

```kotlin
dependencies {
    implementation("com.gcsoftware.mtm:mtm-core-reactor:2.0.0")

    // A partir da 2.0.0 a lib NÃO traz banco: adicione o do seu projeto.
    // R2DBC (POSTGRES/MYSQL):
    implementation("org.springframework.boot:spring-boot-starter-data-r2dbc")
    runtimeOnly("org.postgresql:r2dbc-postgresql") // ou io.asyncer:r2dbc-mysql
    // ou Mongo (MONGO):
    // implementation("org.springframework.boot:spring-boot-starter-data-mongodb-reactive")
}
```

Assim uma aplicação Mongo não sobe o R2DBC do Spring Boot, e vice-versa: não é mais preciso o `spring.autoconfigure.exclude` que a 1.1.0 exigia.

Certifique-se de que seu projeto está configurado para usar os repositórios corretos (ex: GitHub Packages ou Maven Central, conforme a distribuição).

## ⚙️ Configuração

A configuração é feita inteiramente via `application.yml` (ou `.properties`). Você deve definir as credenciais do banco de dados base e os pacotes onde seus repositórios estão localizados.

### Exemplo de `application.yml`

```yaml
mtm:
  data-source:
    type: POSTGRES # ou MYSQL, MONGO
    host: localhost
    port: 5432
    username: meu_usuario
    password: minha_senha
    database: base_db # Nome base para os bancos (ex: base_db-tenant1)
    max-pool-size: 10        # Mongo: o client único. R2DBC: o pool do banco global
    # Só R2DBC (opcionais, com estes padrões):
    tenant-max-pool-size: 5  # conexões por tenant
    max-tenant-pools: 20     # tenants com pool aberto ao mesmo tempo
    idle-timeout: 30m        # pool de tenant sem uso é fechado
    cleanup-interval: 1m     # de quanto em quanto tempo a lib procura pool ocioso

  repositories:
    # Repositórios que SEMPRE acessam o banco global, com ou sem tenant no contexto
    main:
      - "com.exemplo.app.repository.main"
    
    # Repositórios que acessam dados específicos do tenant (Roteamento Dinâmico)
    tenant:
      - "com.exemplo.app.repository.tenant"
```

### Detalhes das Propriedades

*   `mtm.data-source.type`: Tipo do banco de dados (`POSTGRES`, `MYSQL`, `MONGO`).
*   `mtm.data-source.database`: O prefixo ou nome base do banco de dados. O sistema irá procurar/criar conexões para `base_db` (global) ou `base_db-<tenant_id>` (tenant).
*   `mtm.repositories.main`: pacotes de repositórios que SEMPRE usam o banco global, mesmo com tenant no contexto.
*   `mtm.repositories.tenant`: pacotes de repositórios que usam o banco do tenant do contexto (`<database>-<tenant>`); sem tenant, o global.
*   `mtm.repositories.*`: Lista de pacotes onde o Spring Data deve procurar por interfaces de repositório. É **crucial** separar seus repositórios nesses pacotes para que a injeção de dependência funcione corretamente com o contexto certo.
*   **Tenant id**: só letras, números, `-` e `_`, e `<database>-<tenant>` com até 63 caracteres. Outro valor falha com `InvalidTenantException` e nunca vira banco nem pool.

### Conexões

*   **Mongo**: um único client atende todos os tenants; só o banco muda. O total de conexões é `max-pool-size`, não importa quantos tenants existam.
*   **R2DBC**: a conexão do Postgres é presa a um banco, então cada tenant ativo tem um pool. O teto de conexões no banco é `max-pool-size + max-tenant-pools × tenant-max-pool-size` (com os padrões e `max-pool-size: 10`, 110). Dimensione para caber no `max_connections` do Postgres.
    *   Para abrir o pool de um tenant novo com o teto cheio, a lib fecha o pool ocioso usado há mais tempo. Se todos estiverem em uso, a requisição falha com `TenantCapacityExceededException`, em vez de estourar o banco. Pelo repositório, ela chega como causa de uma `DataAccessResourceFailureException` do Spring (o mesmo vale para `InvalidTenantException`).
    *   Pool sem uso há `idle-timeout` é fechado pela própria lib. Não depende de `@EnableScheduling` na aplicação.
    *   Pool em uso nunca é fechado. Conexão só abre quando pedida.

### Transações

*   **R2DBC**: a lib registra dois gerenciadores. `tenantTransactionManager` (também `transactionManager`, o `@Primary`) cobre os repositórios `tenant`: `@Transactional` sem nome usa este. `mainTransactionManager` cobre os `main`: `@Transactional("mainTransactionManager")`. Uma transação não junta o banco global e o do tenant.
*   **Mongo** (exige replica set): registre o gerenciador na aplicação, `ReactiveMongoTransactionManager(tenantAwareReactiveMongoFactory)` para o banco do tenant ou `ReactiveMongoTransactionManager(tenantAwareReactiveMongoFactory.globalDatabaseFactory)` para o global.

### Diagnóstico

`GET /mtm/diagnostics/status` lista os tenants em uso. Fica **desligado** por padrão; ligue com `mtm.diagnostics.enabled: true` e proteja a rota, porque ela expõe os ids dos tenants.

## 🛠️ Como Usar

### 1. Contexto do Tenant (`TenantContext`)

A biblioteca utiliza o `Reactor Context` para propagar o ID do tenant através da cadeia de execução reativa.

Para definir o tenant atual (ex: em um filtro de segurança ou interceptor):

```kotlin
import com.gcsoftware.mtm.tenant.TenantContext

// ... dentro de um fluxo reativo
chain.filter(exchange)
    .contextWrite { ctx -> TenantContext.write(ctx, "tenant-123") }
```

Para ler o tenant atual (caso precise manualmente):

```kotlin
TenantContext.read()
    .flatMap { tenantId -> 
        // Lógica com o tenantId
    }
```

### 2. Estrutura de Pastas Sugerida

Organize seu código para separar claramente o que é global do que é específico de tenant:

```text
src/main/kotlin/com/exemplo/app
├── repository
│   ├── main      // Tabelas de usuários globais, configurações do sistema
│   │   └── UserRepository.kt
│   └── tenant    // Tabelas de produtos, pedidos (específicos de cada cliente)
│       └── ProductRepository.kt
└── service
    └── ...
```

### 3. Injeção de Dependência

Basta injetar seus repositórios normalmente. O MTM cuidará de fornecer a conexão correta baseada no pacote do repositório e no contexto atual.

```kotlin
@Service
class ProductService(private val productRepository: ProductRepository) {
    
    fun findAll() = productRepository.findAll() // Automaticamente busca no banco do tenant atual
}
```

## 🏗️ Arquitetura Interna

O núcleo do funcionamento reside no `TenantAwareConnectionFactory`. Ele intercepta a criação de conexões R2DBC:

1.  Verifica se há um `tenant-id` no Contexto Reativo.
2.  Se houver, busca (ou cria) um pool de conexões específico para aquele tenant (ex: conectando em `db_tenant_123`).
3.  Se não houver, utiliza o pool global (ex: conectando em `db_global`).
4.  Os pools são cacheados e descartados após um período de inatividade para economizar recursos.

---
**Desenvolvido por GC Software**
