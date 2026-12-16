package com.example.reader.ingestion;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.*;

class ExtractionDiagnosticsTest {
    @Test void flagsDebrisAndBoundaryDamageWithoutChangingText() {
        var rows=List.of(new ExtractionDiagnostics.Row(1,"Ὁ Μπίλμπο νόμιζε",1,1,null),
                new ExtractionDiagnostics.Row(2,"πως άκουγε έναν θόρυβο.",2,2,null),
                new ExtractionDiagnostics.Row(3,"SS = Ky SS es",2,2,null),
                new ExtractionDiagnostics.Row(4,"»",2,2,null),
                new ExtractionDiagnostics.Row(5,"a\uFFFD",2,2,null));
        var report=ExtractionDiagnostics.inspect(10,"el","pdf-prose",rows);
        assertThat(report.counts()).containsKeys("possible_boundary_split","unexpected_script","punctuation_fragment","encoding_damage");
        assertThat(rows.get(2).text()).isEqualTo("SS = Ky SS es");
        assertThat(report.findings().getFirst().rule()).isEqualTo("encoding_damage");
        assertThat(report.findings().getFirst().previousText()).isEqualTo("»");
    }
    @Test void doesNotFlagShortNamesOrOrdinaryPoetryAndPlayLines() {
        var rows=List.of(new ExtractionDiagnostics.Row(1,"MEDEA",1,1,"MEDEA"),
                new ExtractionDiagnostics.Row(2,"No!",2,2,"JASON"),
                new ExtractionDiagnostics.Row(3,"νύχτα",3,3,null));
        assertThat(ExtractionDiagnostics.inspect(1,"el","text-play",rows).warningCount()).isZero();
        assertThat(ExtractionDiagnostics.inspect(1,"el","text-prose",rows).warningCount()).isZero();
    }
    @Test void repeatedPdfPageOpeningsAreHintsNotAutomaticDeletions() {
        var rows=IntStream.range(1,4).mapToObj(i->new ExtractionDiagnostics.Row(i,"THE HOBBIT",i,i,null)).toList();
        assertThat(ExtractionDiagnostics.inspect(1,"en","pdf-prose",rows).counts()).containsEntry("repeated_page_opening",3);
        assertThat(ExtractionDiagnostics.inspect(1,"en","pdf-play",rows).warningCount()).isZero();
    }
    @Test void capsDetailsButCountsEveryWarning() {
        var rows=IntStream.range(1,301).mapToObj(i->new ExtractionDiagnostics.Row(i,"»",1,1,null)).toList();
        var report=ExtractionDiagnostics.inspect(1,"el","pdf-prose",rows);
        assertThat(report.warningCount()).isEqualTo(300);assertThat(report.findings()).hasSize(200);assertThat(report.truncated()).isTrue();
    }
}
