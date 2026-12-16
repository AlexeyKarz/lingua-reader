package com.example.reader.dictionary;

import com.example.reader.support.PostgresIntegrationTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "mlr.admin.enabled=false")
class DictionaryWarmupServiceIntegrationTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired DictionaryRepository repository;
    @Autowired DictionaryService dictionaryService;

    @TempDir Path dictionaryDir;

    @Test
    void pythonImporterEnrichesExistingEntriesInIsolatedPostgres() throws Exception {
        Path scripts = Path.of("python-embed").toAbsolutePath();
        Path python = scripts.resolve(".venv/bin/python");
        Assumptions.assumeTrue(Files.isExecutable(python), "Python importer virtualenv is not installed");
        var builder = new ProcessBuilder(python.toString(), "-m", "unittest", "test_import_dictionary.py")
                .directory(scripts.toFile()).redirectErrorStream(true);
        try (var connection = jdbc.getDataSource().getConnection()) {
            // Credentials belong only to PostgresIntegrationTest's disposable database.
            String url = connection.getMetaData().getURL().split("\\?", 2)[0]
                    .replace("jdbc:postgresql://", "postgresql://mlr:mlr_password@");
            builder.environment().put("DICTIONARY_TEST_DATABASE_URL", url);
        }
        var process = builder.start();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished) process.destroyForcibly();
        assertThat(finished).as("Python importer tests finish within 30 seconds").isTrue();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.exitValue()).withFailMessage(output).isZero();
    }

    @Test
    void importsOnlyTermsUsedByTheIngestedEdition() throws Exception {
        String title = "Dictionary warmup " + UUID.randomUUID();
        long workId = jdbc.queryForObject(
                "insert into work(title, original_lang) values (?, 'el') returning id", Long.class, title);
        long editionId = jdbc.queryForObject(
                "insert into edition(work_id, lang, source_uri, format) values (?, 'el', 'test://dictionary', 'text-play') returning id",
                Long.class, workId);
        long chapterId = jdbc.queryForObject(
                "insert into segment(edition_id, level, ord, text) values (?, 'chapter', 1, 'Play') returning id",
                Long.class, editionId);
        long paragraphId = jdbc.queryForObject(
                "insert into segment(edition_id, level, ord, parent_id, text) values (?, 'paragraph', 1, ?, 'ταξείδι κόσμος') returning id",
                Long.class, editionId, chapterId);
        jdbc.update("insert into segment(edition_id, level, ord, parent_id, text) values (?, 'sentence', 1, ?, 'ταξείδι κόσμος')",
                editionId, paragraphId);

        Files.writeString(dictionaryDir.resolve("el.jsonl"), """
                {"word":"ταξίδι","lang_code":"el","pos":"noun","sounds":[{"ipa":"taˈksi.ði"}],"senses":[{"glosses":["μετακίνηση"],"translations":[{"code":"ru","word":"путешествие"}]}]}
                {"word":"ταξίδι","lang_code":"el","pos":"noun","sounds":[{"ipa":"taˈksi.ði","tags":["standard"]}],"senses":[{"glosses":["μετακίνηση"],"translations":[{"code":"ru","word":"путешествие"}]}]}
                {"word":"ταξείδι","lang_code":"el","pos":"noun","sounds":[{"ipa":"taˈksi.ði","raw_tags":["alternative spelling"]}],"senses":[{"glosses":["παρωχημένη γραφή του ταξίδι"],"form_of":[{"word":"ταξίδι"}]}]}
                {"word":"άσχετο","lang_code":"el","pos":"adj","senses":[{"glosses":["irrelevant"]}]}
                """);

        DictionaryWarmupService service = new DictionaryWarmupService(jdbc, mapper, dictionaryDir.toString());
        DictionaryWarmupService.WarmupResult result = service.warmup(
                editionId, "el", List.of("ru"), null, 1, 1, 1);

        try {
            assertThat(result.terms()).isEqualTo(2);
            assertThat(result.imported()).isEqualTo(3);
            var entries = repository.findEntries("el", "ru", "ταξείδι");
            assertThat(entries).hasSize(2);
            assertThat(entries.stream().filter(entry -> entry.surface().equals("ταξείδι")).findFirst().orElseThrow().pronunciations())
                    .containsExactly(new DictionaryPronunciation("taˈksi.ði", List.of("alternative spelling"), ""));
            assertThat(entries.stream().filter(entry -> entry.surface().equals("ταξίδι")).findFirst().orElseThrow().pronunciations())
                    .containsExactlyInAnyOrder(new DictionaryPronunciation("taˈksi.ði", List.of(), ""),
                            new DictionaryPronunciation("taˈksi.ði", List.of("standard"), ""));
            var lookup = dictionaryService.lookup("ταξείδι", "el", "ru");
            assertThat(lookup.formattedText()).contains("IPA: taˈksi.ði");
            assertThat(mapper.valueToTree(lookup).path("entries").get(0).path("pronunciations").isArray()).isTrue();
            // Repeat warmup is idempotent and keeps pronunciation variants already stored.
            assertThat(service.warmup(editionId, "el", List.of("ru"), null, 1, 1, 1).imported()).isZero();
            assertThat(jdbc.queryForObject(
                    "select translations_json->>0 from dictionary_entry where source_lang='el' and target_lang='ru' and normalized='ταξίδι'",
                    String.class)).isEqualTo("путешествие");
            assertThat(jdbc.queryForObject(
                    "select base_normalized from dictionary_entry where source_lang='el' and target_lang='ru' and normalized='ταξείδι'",
                    String.class)).isEqualTo("ταξίδι");
            assertThat(jdbc.queryForObject(
                    "select count(*) from dictionary_entry where source_lang='el' and normalized='άσχετο'",
                    Integer.class)).isZero();
        } finally {
            jdbc.update("delete from dictionary_entry where source_lang='el' and target_lang='ru' and normalized in ('ταξείδι', 'ταξίδι')");
            jdbc.update("delete from segment where edition_id = ?", editionId);
            jdbc.update("delete from edition where id = ?", editionId);
            jdbc.update("delete from work where id = ?", workId);
        }
    }
}
