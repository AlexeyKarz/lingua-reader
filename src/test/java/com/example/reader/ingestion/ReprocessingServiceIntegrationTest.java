package com.example.reader.ingestion;

import com.example.reader.support.PostgresIntegrationTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.nio.file.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"translate.provider=stub","mlr.admin.enabled=false"})
class ReprocessingServiceIntegrationTest extends PostgresIntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired PlatformTransactionManager transactions;
    @Autowired IngestionFacade ingestion;
    @Autowired LiteraryEditionGenerationService generation;
    @Autowired ResourceLoader resources;
    @TempDir Path directory;
    ReprocessingService service;
    SemanticAlignmentClient client;
    long work,source,target,third,oldSource;

    @BeforeEach void setup() throws Exception {
        client=mock(SemanticAlignmentClient.class);
        when(client.enabled()).thenReturn(true);
        when(client.alignBook(anyList(),anyList(),anyString(),anyString())).thenAnswer(call -> {
            List<SemanticAlignmentClient.Sentence> a=call.getArgument(0),b=call.getArgument(1);
            return new SemanticAlignmentClient.Response("semantic-book-v1","none",List.of(
                new SemanticAlignmentClient.Group(a.stream().map(SemanticAlignmentClient.Sentence::id).toList(),
                    b.stream().map(SemanticAlignmentClient.Sentence::id).toList(),.91)));
        });
        when(client.embed(anyList(),anyString())).thenAnswer(call -> {
            List<?> sentences=call.getArgument(0);
            return new SemanticAlignmentClient.Embeddings("test-windows",sentences.stream().map(s->Collections.nCopies(384,.01)).toList());
        });
        var properties=new IngestionUploadProperties();properties.setDir(directory);
        service=new ReprocessingService(db,json,transactions,Runnable::run,ingestion,generation,client,resources,new IngestionUploadStorage(properties),new TranslationPassages(db,json),new ExtractionDiagnostics(db));
        when(client.align(anyList(),anyList(),anyString(),anyString())).thenAnswer(call -> {
            List<SemanticAlignmentClient.Sentence> a=call.getArgument(0),b=call.getArgument(1);
            return new SemanticAlignmentClient.Response("semantic-passage-v1","none",List.of(
                new SemanticAlignmentClient.Group(a.stream().map(SemanticAlignmentClient.Sentence::id).toList(),
                    b.stream().map(SemanticAlignmentClient.Sentence::id).toList(),.91)));
        });
        work=db.queryForObject("insert into work(title,author,original_lang) values (?,'Test author','en') returning id",Long.class,"Reprocess "+UUID.randomUUID());
        Path file=directory.resolve("source.txt");Files.writeString(file,"New source one. New source two.");
        source=edition("en",file.toUri().toString());target=edition("de","file:/missing.epub");third=edition("el","file:/missing.pdf");
        oldSource=sentence(source,"Old source.");long right=sentence(target,"Alter Text.");long other=sentence(third,"Παλιό κείμενο.");
        link(source,target,oldSource,right);link(source,third,oldSource,other);
        db.update("insert into embedding(segment_id,model,vec) values (?,'old',?::vector)",oldSource,json.writeValueAsString(Collections.nCopies(384,.02)));
    }
    @AfterEach void cleanup(){db.update("delete from work where id=?",work);}

    @Test void alignmentPreviewApplyAndRollbackPreserveContentAndOtherPairs() {
        var original=links();
        long id=service.start(request("alignment",List.of()));
        assertThat(service.get(id).get("status")).isEqualTo("READY");
        assertThat(links()).isEqualTo(original);
        service.apply(id,false);
        assertThat(method(target)).startsWith("reprocess-book-v1");
        assertThat(method(third)).isEqualTo("old");
        assertThat(db.queryForObject("select text from segment where id=?",String.class,oldSource)).isEqualTo("Old source.");
        service.apply(id,true);
        assertThat(links()).isEqualTo(original);
        assertThat(service.get(id).get("status")).isEqualTo("ROLLED_BACK");
    }

    @Test void extractionIsStagedRebuildsSharedPairsAndRestoresExactIdsAndEmbeddings() {
        var original=links();
        String oldVector=db.queryForObject("select vec::text from embedding where segment_id=?",String.class,oldSource);
        long id=service.start(request("extraction",List.of(source)));
        assertThat(service.get(id)).containsEntry("status","READY");
        assertThat(service.comparisonHtml(id)).contains("Old source.","New source one.","#"+third);
        assertThat(links()).isEqualTo(original);
        assertThat(db.queryForObject("select text from segment where id=?",String.class,oldSource)).isEqualTo("Old source.");
        service.apply(id,false);
        assertThat(db.queryForObject("select count(*) from segment where edition_id=? and level='sentence'",Integer.class,source)).isEqualTo(2);
        assertThat(db.queryForObject("select count(*) from embedding b join segment s on s.id=b.segment_id where s.edition_id=?",Integer.class,source)).isEqualTo(2);
        assertThat(method(target)).startsWith("reprocess-book");assertThat(method(third)).startsWith("reprocess-book");
        service.apply(id,true);
        assertThat(links()).isEqualTo(original);
        assertThat(db.queryForObject("select text from segment where id=?",String.class,oldSource)).isEqualTo("Old source.");
        assertThat(db.queryForObject("select vec::text from embedding where segment_id=?",String.class,oldSource)).isEqualTo(oldVector);
    }

    @Test void failedWorkerLeavesExistingEditionAndLinksUntouched() throws Exception {
        when(client.alignBook(anyList(),anyList(),anyString(),anyString())).thenThrow(new IllegalStateException("worker unavailable"));
        var original=links();
        long id=service.start(request("extraction",List.of(source)));
        assertThat(service.get(id)).containsEntry("status","FAILED");
        assertThat(links()).isEqualTo(original);
        assertThat(db.queryForObject("select text from segment where id=?",String.class,oldSource)).isEqualTo("Old source.");
        assertThatThrownBy(()->service.apply(id,false)).hasMessageContaining("not ready");
    }

    @Test void changedWorkBlocksStaleApplyAndRollback() {
        long id=service.start(request("alignment",List.of()));
        db.update("update segment set text='Changed elsewhere' where id=?",oldSource);
        assertThatThrownBy(()->service.apply(id,false)).hasMessageContaining("changed");
        long fresh=service.start(request("alignment",List.of()));service.apply(fresh,false);
        db.update("update segment set text='Changed again' where id=?",oldSource);
        assertThatThrownBy(()->service.apply(fresh,true)).hasMessageContaining("changed");
    }

    @Test void regenerationUsesTheSelectedSourceAndKeepsOldTranslationUntilApply() {
        db.update("update edition set source_uri=?,format='ai-literary',translator='AI literary translation' where id=?",
                "ai-literary://en/de/"+work,target);
        long newer=edition("en","file:/different.txt");sentence(newer,"Do not translate this newer edition.");
        var request=new ReprocessingService.Request(source,target,"regenerate",List.of(),target,true,false,null,Map.of(),null,null);
        long id=service.start(request);
        assertThat(service.get(id)).containsEntry("status","READY");
        assertThat(db.queryForObject("select text from segment where edition_id=? and level='sentence'",String.class,target)).isEqualTo("Alter Text.");
        service.apply(id,false);
        assertThat(db.queryForObject("select string_agg(text,' ') from segment where edition_id=? and level='sentence'",String.class,target))
                .contains("Old source").doesNotContain("newer edition");
        service.apply(id,true);
        assertThat(db.queryForObject("select text from segment where edition_id=? and level='sentence'",String.class,target)).isEqualTo("Alter Text.");
    }

    @Test void rejectsMissingFilesOutOfScopeEditionsAndUnconfirmedPaidCalls() throws Exception {
        assertThatThrownBy(()->service.start(request("extraction",List.of(target)))).hasMessageContaining("missing");
        var paid=new ReprocessingService.Request(source,target,"extraction",List.of(source),null,false,true,null,Map.of(),null,null);
        assertThatThrownBy(()->service.start(paid)).hasMessageContaining("confirmation");
        assertThatThrownBy(()->service.start(request("extraction",List.of(third)))).hasMessageContaining("selected pair");
        verify(client,never()).alignBook(anyList(),anyList(),anyString(),anyString());
        verify(client,never()).embed(anyList(),anyString());
    }

    @Test void replacementUploadReusesMetadataAndCanRollBackWithoutTheOldFile() throws Exception {
        Path replacement=directory.resolve("replacement.txt");Files.writeString(replacement,"Ein neuer Text.");
        var request=new ReprocessingService.Request(source,target,"extraction",List.of(target),null,false,false,null,
                Map.of(target,replacement.toUri().toString()),null,null);
        long id=service.start(request);
        assertThat(service.get(id)).containsEntry("status","READY");
        service.apply(id,false);
        assertThat(db.queryForObject("select source_uri from edition where id=?",String.class,target)).isEqualTo(replacement.toUri().toString());
        assertThat(db.queryForObject("select text from segment where edition_id=? and level='sentence'",String.class,target)).isEqualTo("Ein neuer Text.");
        service.apply(id,true);
        assertThat(db.queryForObject("select source_uri from edition where id=?",String.class,target)).isEqualTo("file:/missing.epub");
        assertThat(db.queryForObject("select text from segment where edition_id=? and level='sentence'",String.class,target)).isEqualTo("Alter Text.");
    }

    @Test void failedPublicationRollsBackDeletesAndLeavesTheRunReady() {
        var original=links();
        long id=service.start(request("extraction",List.of(source)));
        assertThat(service.get(id)).containsEntry("status","READY");
        // Simulate a damaged candidate: the FK failure occurs after old content has been deleted in the transaction.
        db.update("update ingestion_reprocess set candidate=jsonb_set(candidate,'{alignment,0,left_segment_id}','999999999999'::jsonb) where id=?",id);
        assertThatThrownBy(()->service.apply(id,false)).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(links()).isEqualTo(original);
        assertThat(db.queryForObject("select text from segment where id=?",String.class,oldSource)).isEqualTo("Old source.");
        assertThat(service.get(id)).containsEntry("status","READY");
    }

    @Test void aSeparateReaderConnectionSeesOldContentDuringPreparation() throws Exception {
        when(client.alignBook(anyList(),anyList(),anyString(),anyString())).thenAnswer(call -> {
            try(var connection=Objects.requireNonNull(db.getDataSource()).getConnection();
                var statement=connection.prepareStatement("select text from segment where id=?")) {
                statement.setLong(1,oldSource);
                try(var result=statement.executeQuery()) {
                    assertThat(result.next()).isTrue();assertThat(result.getString(1)).isEqualTo("Old source.");
                }
            }
            throw new IllegalStateException("Stop after visibility check");
        });
        long id=service.start(request("extraction",List.of(source)));
        assertThat(service.get(id)).containsEntry("status","FAILED");
        assertThat(service.get(id).get("error")).isEqualTo("Stop after visibility check");
    }

    @Test void fullComparisonEscapesBookMarkupAndKeepsUnmatchedText() {
        db.update("update segment set text=? where id=?","<script>alert('book text')</script>",oldSource);
        long id=service.start(request("alignment",List.of()));
        assertThat(service.get(id)).containsEntry("status","READY");
        assertThat(service.comparisonHtml(id)).contains("&lt;script&gt;","&#39;book text&#39;","Prepared replacement","Unmatched counterpart sentences")
                .doesNotContain("<script>");
    }

    @Test void verifiedPassagesAreReusedInBothDirectionsAndRestoredOnRollback() throws Exception {
        var passages=new TranslationPassages(db,json);
        passages.record(work,source,target,segments(source),segments(target));
        long secondSource=sentence(source,"Second source."),secondTarget=sentence(target,"Zweiter Text.");
        passages.record(work,source,target,List.of(new SemanticAlignmentClient.Sentence(secondSource,"Second source.")),
                List.of(new SemanticAlignmentClient.Sentence(secondTarget,"Zweiter Text.")));
        var original=db.queryForList("select * from translation_passage where work_id=? order by id",work);
        long id=service.start(new ReprocessingService.Request(target,source,"alignment",List.of(),null,false,false,null,Map.of(),null,null));
        assertThat(service.get(id)).containsEntry("status","READY");
        verify(client,times(2)).align(anyList(),anyList(),eq("de"),eq("en"));
        verify(client,never()).alignBook(anyList(),anyList(),anyString(),anyString());
        service.apply(id,false);service.apply(id,true);
        assertThat(db.queryForList("select * from translation_passage where work_id=? order by id",work)).isEqualTo(original);
        long extraction=service.start(request("extraction",List.of(source)));
        assertThat(service.get(extraction)).containsEntry("status","READY");
        assertThat(db.queryForList("select * from translation_passage where work_id=? order by id",work)).isEqualTo(original);
        service.apply(extraction,false);
        assertThat(db.queryForObject("select count(*) from translation_passage where work_id=?",Integer.class,work)).isZero();
        service.apply(extraction,true);
        assertThat(db.queryForList("select * from translation_passage where work_id=? order by id",work)).isEqualTo(original);
    }

    @Test void staleOrPartialProvenanceIsNotTrusted() throws Exception {
        var passages=new TranslationPassages(db,json);
        passages.record(work,source,target,segments(source),segments(target));
        db.update("update segment set text='Changed text, same ID' where id=?",oldSource);
        long id=service.start(request("alignment",List.of()));
        assertThat(service.get(id)).containsEntry("status","READY");
        verify(client).alignBook(anyList(),anyList(),anyString(),anyString());
        verify(client,never()).align(anyList(),anyList(),anyString(),anyString());
        assertThat(service.get(id).get("preview").toString()).contains("no complete, unchanged passage provenance");
    }

    @Test void changingProvenanceBlocksStaleApply() {
        long id=service.start(request("alignment",List.of()));
        new TranslationPassages(db,json).record(work,source,target,segments(source),segments(target));
        assertThatThrownBy(()->service.apply(id,false)).hasMessageContaining("changed");
    }

    private List<SemanticAlignmentClient.Sentence> segments(long edition) {
        return db.query("select id,text from segment where edition_id=? and level='sentence' order by id",
                (r,n)->new SemanticAlignmentClient.Sentence(r.getLong(1),r.getString(2)),edition);
    }

    private ReprocessingService.Request request(String mode,List<Long> changed) {
        return new ReprocessingService.Request(source,target,mode,changed,null,false,false,null,Map.of(),null,null);
    }
    private long edition(String lang,String uri) {
        return db.queryForObject("insert into edition(work_id,lang,source_uri,format) values (?,?,?,'text-prose') returning id",Long.class,work,lang,uri);
    }
    private long sentence(long edition,String text) {
        long chapter=db.queryForObject("insert into segment(edition_id,level,ord,text) values (?,'chapter',1,'Chapter') returning id",Long.class,edition);
        long paragraph=db.queryForObject("insert into segment(edition_id,level,ord,parent_id,text) values (?,'paragraph',1,?,?) returning id",Long.class,edition,chapter,text);
        return db.queryForObject("insert into segment(edition_id,level,ord,parent_id,text) values (?,'sentence',1,?,?) returning id",Long.class,edition,paragraph,text);
    }
    private void link(long a,long b,long l,long r){db.update("insert into alignment(work_id,edition_src_id,edition_tgt_id,left_segment_id,right_segment_id,method,score) values (?,?,?,?,?,'old',.5)",work,a,b,l,r);}
    private List<Map<String,Object>> links(){return db.queryForList("select * from alignment where work_id=? order by id",work);}
    private String method(long target){return db.queryForObject("select method from alignment where edition_tgt_id=? limit 1",String.class,target);}
}
