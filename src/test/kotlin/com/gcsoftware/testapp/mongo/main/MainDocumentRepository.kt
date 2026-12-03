package com.gcsoftware.testapp.mongo.main

import com.gcsoftware.testapp.mongo.TestDocument
import org.springframework.data.mongodb.repository.ReactiveMongoRepository

/** Pacote listado em `mtm.repositories.main`. */
interface MainDocumentRepository : ReactiveMongoRepository<TestDocument, String>
