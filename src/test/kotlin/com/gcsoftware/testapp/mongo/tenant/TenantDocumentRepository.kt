package com.gcsoftware.testapp.mongo.tenant

import com.gcsoftware.testapp.mongo.TestDocument
import org.springframework.data.mongodb.repository.ReactiveMongoRepository

/** Pacote listado em `mtm.repositories.tenant`. */
interface TenantDocumentRepository : ReactiveMongoRepository<TestDocument, String>
