package com.example.reader.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.*;
import java.util.ArrayList;
import static org.assertj.core.api.Assertions.*;

/** Optional real-book audit; reads ignored snapshots only, never the application database. */
@EnabledIfEnvironmentVariable(named="MLR_DIAGNOSTICS_SNAPSHOT_DIR", matches=".+")
class ExtractionDiagnosticsSnapshotTest {
    @Test void auditRetainedHobbitSnapshotWithoutModifyingText() throws Exception {
        var json=new ObjectMapper();
        Path input=Path.of(System.getenv("MLR_DIAGNOSTICS_SNAPSHOT_DIR"),"hobbit","snapshot.json");
        byte[] before=Files.readAllBytes(input); var book=json.readTree(before);
        var rows=new ArrayList<ExtractionDiagnostics.Row>();
        for(var s:book.path("sentences").get(0)) rows.add(new ExtractionDiagnostics.Row(s.path("id").asLong(),s.path("text").asText(),
                s.path("paragraph").asLong(),s.path("chapter").asLong(),null));
        var report=ExtractionDiagnostics.inspect(book.path("editions").get(0).path("id").asLong(),"el","pdf-prose",rows);
        assertThat(report.sentences()).isEqualTo(rows.size());
        assertThat(Files.readAllBytes(input)).isEqualTo(before);
        Path destination=Path.of("build","reports","ingestion-diagnostics");Files.createDirectories(destination);
        json.writerWithDefaultPrettyPrinter().writeValue(destination.resolve("hobbit-el.json").toFile(),report);
        System.out.println("Hobbit extraction hints: "+report.counts()+" ("+report.warningCount()+" total)");
    }
}
