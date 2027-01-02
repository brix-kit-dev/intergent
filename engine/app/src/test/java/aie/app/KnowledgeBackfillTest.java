package aie.app;

import static org.assertj.core.api.Assertions.assertThat;

import aie.adapters.storepg.PgDatabase;
import aie.adapters.storepg.PgSearch;
import aie.adapters.storepg.PgVectors;
import aie.adapters.storepg.TestDatabase;
import aie.core.tenancy.api.ApiKeyLookup.Owner;
import aie.modules.knowledge.api.KnowledgeBases;
import aie.modules.knowledge.internal.DatabaseKnowledgeBases;
import aie.ports.SearchPort;
import aie.ports.SearchPort.Hit;
import aie.ports.SearchScope;
import aie.ports.VectorStorePort;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The documents that an engine of M4 took in are there, and found, once the newer scripts of the knowledge module have run.
 * That module is migrated up to V4 first, as migrate does it, with documents of two tenants; then migrate runs the whole
 * way.
 */
@Testcontainers
class KnowledgeBackfillTest {

    @Container
    private static final PostgreSQLContainer DATABASE = TestDatabase.container();

    /** All that the two tables have of each piece, but for who may see it, which is said of the document since point 159. */
    private static final String INDEX = """
            SELECT concat_ws(' ', tenant_id, application_id, document_id, version, tokenizer, position, terms, size)
            FROM engine.knowledge_search_terms
            UNION ALL
            SELECT concat_ws(' ', tenant_id, application_id, document_id, version, space, position, embedding) FROM engine.knowledge_vectors
            ORDER BY 1
            """;

    @Test
    void whatWasTakenInBeforeIsThere() throws Exception {
        migrateUpToM4();
        TestDatabase.asAdmin(DATABASE, """
                SET search_path = engine;
                INSERT INTO knowledge_documents (document_id, tenant_id, application_id, external_id, version, searchable_version)
                VALUES ('doc_1', 'ten_1', 'app_1', 'faq', 2, 1), ('doc_2', 'ten_2', 'app_2', 'faq', 1, 1),
                       ('doc_3', 'ten_1', 'app_1', 'prices', 1, NULL);
                INSERT INTO knowledge_document_versions
                    (tenant_id, document_id, version, job_id, title, data_class, acl, content, content_hash)
                VALUES ('ten_1', 'doc_1', 1, 'job_1', 'Hours', 'public', '{public}', 'From ten. Until seven.', repeat('a', 64)),
                       ('ten_1', 'doc_1', 2, 'job_2', 'Hours', 'public', '{public}', 'From nine.', repeat('b', 64)),
                       ('ten_2', 'doc_2', 1, 'job_3', 'Hours', 'internal', '{public}', 'From noon.', repeat('c', 64)),
                       ('ten_1', 'doc_3', 1, 'job_4', 'Prices', 'public', '{public}', 'From 100 yen.', repeat('d', 64));
                INSERT INTO knowledge_chunks (tenant_id, document_id, version, position, content)
                VALUES ('ten_1', 'doc_1', 1, 1, 'From ten.'), ('ten_1', 'doc_1', 1, 2, 'Until seven.'),
                       ('ten_2', 'doc_2', 1, 1, 'From noon.');
                INSERT INTO knowledge_search_terms
                    (tenant_id, document_id, version, position, application_id, data_class, acl, tokenizer, terms)
                VALUES ('ten_1', 'doc_1', 1, 1, 'app_1', 'public', '{public}', 'cjk-bigrams-1', 'hours:1A ten:2'),
                       ('ten_1', 'doc_1', 1, 2, 'app_1', 'public', '{public}', 'cjk-bigrams-1', 'hours:1A seven:2'),
                       ('ten_2', 'doc_2', 1, 1, 'app_2', 'internal', '{public}', 'cjk-bigrams-1', 'hours:1A noon:2');
                INSERT INTO knowledge_vectors
                    (tenant_id, document_id, version, space, position, application_id, data_class, acl, embedding)
                VALUES ('ten_1', 'doc_1', 1, 'test/vectors/2', 1, 'app_1', 'public', '{public}', '[1,0]'),
                       ('ten_1', 'doc_1', 1, 'test/vectors/2', 2, 'app_1', 'public', '{public}', '[0,1]'),
                       ('ten_2', 'doc_2', 1, 'test/vectors/2', 1, 'app_2', 'internal', '{public}', '[1,1]');
                """);
        List<String> before = TestDatabase.firstColumn(DATABASE, INDEX);
        assertThat(before).hasSize(6);

        assertThat(MigrateRole.run(
                        "--engine.database.url=" + DATABASE.getJdbcUrl(), "--engine.owner.password=" + TestDatabase.OWNER_PASSWORD))
                .isZero();

        assertThat(TestDatabase.firstColumn(DATABASE, INDEX)).isEqualTo(before);
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', tenant_id, application_id, document_id, version, content) FROM engine.knowledge_document_versions ORDER BY 1
                """)).containsExactly("ten_1 app_1 doc_1 1 From ten. Until seven.", "ten_1 app_1 doc_1 2 From nine.",
                "ten_1 app_1 doc_3 1 From 100 yen.", "ten_2 app_2 doc_2 1 From noon.");
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', d.tenant_id, d.application_id, b.external_id, d.external_id, d.document_id)
                FROM engine.knowledge_documents d JOIN engine.knowledge_bases b USING (tenant_id, application_id, knowledge_base_id) ORDER BY 1
                """)).as("point 158-2: what was there is in default").containsExactly("ten_1 app_1 default faq doc_1",
                "ten_1 app_1 default prices doc_3", "ten_2 app_2 default faq doc_2");
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT concat_ws(' ', r.tenant_id, r.application_id, b.external_id, r.reader, r.document_id, r.version, r.data_class)
                FROM engine.knowledge_readers r JOIN engine.knowledge_bases b USING (tenant_id, application_id, knowledge_base_id) ORDER BY 1
                """)).as("point 159: who may see what searches find").containsExactly("ten_1 app_1 default public doc_1 1 public",
                "ten_2 app_2 default public doc_2 1 internal");
        theEngineWorksWithThem();
    }

    /**
     * Point 158-1: each of the two tables of the index is in 32 parts by application, and nothing is left of how they were.
     * Point 158-2: the knowledge base that the scripts have made is the one that the engine takes for default.
     */
    private static void theEngineWorksWithThem() throws SQLException {
        assertThat(TestDatabase.firstColumn(DATABASE, """
                SELECT relname || ' ' || relforcerowsecurity || ' ' || (SELECT count(*) FROM pg_inherits WHERE inhparent = c.oid) FROM pg_class c
                WHERE relnamespace = 'engine'::regnamespace AND relkind IN ('r', 'p') AND relname LIKE 'knowledge\\_%' AND NOT relispartition
                ORDER BY relname
                """)).containsExactly("knowledge_bases true 0", "knowledge_chunks true 0", "knowledge_document_versions true 0", "knowledge_documents true 0",
                "knowledge_file_pages true 0", "knowledge_files true 0", "knowledge_readers true 0", "knowledge_search_terms true 32", "knowledge_vector_jobs true 0", "knowledge_vectors true 32",
                "knowledge_word_counts true 0", "knowledge_word_totals true 0");
        PgDatabase database = new PgDatabase(new DriverManagerDataSource(DATABASE.getJdbcUrl(), "engine_app", TestDatabase.APP_PASSWORD),
                Duration.ofSeconds(30));
        KnowledgeBases bases = new DatabaseKnowledgeBases(database);
        assertThat(bases.list(new Owner("key_1", "ten_1", "app_1"), "", 10)).extracting(KnowledgeBases.KnowledgeBase::externalId)
                .containsExactly("default");
        SearchScope scope = new SearchScope("app_1",
                TestDatabase.firstColumn(DATABASE, "SELECT knowledge_base_id FROM engine.knowledge_bases WHERE tenant_id = 'ten_1'"),
                List.of("public"), List.of("public"), null);
        assertThat(new PgSearch(database).find("ten_1",
                new SearchPort.Question(scope, "seven", 10))).containsExactly(new Hit("doc_1", 1, 2));
        assertThat(new PgVectors(database).find("ten_1", new VectorStorePort.Question(scope, "test/vectors/2", new float[] {1, 0}, 1)))
                .containsExactly(new Hit("doc_1", 1, 1));

        database.inTenantTx("ten_1", tx -> tx.update("DELETE FROM knowledge_documents WHERE document_id = 'doc_1'"));
        assertThat(TestDatabase.firstColumn(DATABASE, INDEX)).hasSize(2).allMatch(row -> row.startsWith("ten_2 app_2 doc_2 1 "));
    }

    private static void migrateUpToM4() throws Exception {
        assertThat(TestDatabase.createRoles(
                        DATABASE, "owner_password=" + TestDatabase.OWNER_PASSWORD, "app_password=" + TestDatabase.APP_PASSWORD)
                .getExitCode()).isZero();
        PGSimpleDataSource owner = new PGSimpleDataSource();
        owner.setUrl(DATABASE.getJdbcUrl());
        owner.setUser("engine_owner");
        owner.setPassword(TestDatabase.OWNER_PASSWORD);
        owner.setOptions("-c row_security=off");
        Flyway.configure().dataSource(owner).schemas("engine").createSchemas(false).table("flyway_history_knowledge")
                .locations("classpath:db/migration/knowledge").baselineOnMigrate(true).baselineVersion("0")
                .target("4").load().migrate();
    }
}
