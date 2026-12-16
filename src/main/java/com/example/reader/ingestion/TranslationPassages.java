package com.example.reader.ingestion;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** Durable, exact batch boundaries. Text snapshots invalidate provenance after edits or re-extraction. */
@Component
public class TranslationPassages {
    public record Passage(List<SemanticAlignmentClient.Sentence> source, List<SemanticAlignmentClient.Sentence> target) {}
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public TranslationPassages(JdbcTemplate db, ObjectMapper json) { this.db=db; this.json=json; }

    public void record(long work, long source, long target,
                       List<SemanticAlignmentClient.Sentence> left, List<SemanticAlignmentClient.Sentence> right) {
        try {
            db.update("""
                insert into translation_passage(work_id,source_edition_id,target_edition_id,ord,source_segments,target_segments)
                values (?,?,?,(select coalesce(max(ord),0)+1 from translation_passage where source_edition_id=? and target_edition_id=?),?::jsonb,?::jsonb)
                """,work,source,target,source,target,json.writeValueAsString(left),json.writeValueAsString(right));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    public void invalidate(long edition) {
        db.update("delete from translation_passage where source_edition_id=? or target_edition_id=?",edition,edition);
    }

    public Optional<List<Passage>> matching(long source, long target,
            List<SemanticAlignmentClient.Sentence> left, List<SemanticAlignmentClient.Sentence> right) {
        var rows=db.queryForList("""
            select * from translation_passage where
              (source_edition_id=? and target_edition_id=?) or (source_edition_id=? and target_edition_id=?)
            order by ord
            """,source,target,target,source);
        if(rows.isEmpty()) return Optional.empty();
        var passages=new ArrayList<Passage>();
        try {
            for(var row:rows) {
                if(!"translation-batch-v1".equals(row.get("version"))) return Optional.empty();
                boolean forward=((Number)row.get("source_edition_id")).longValue()==source;
                var a=json.readValue(row.get(forward?"source_segments":"target_segments").toString(), new TypeReference<List<SemanticAlignmentClient.Sentence>>() {});
                var b=json.readValue(row.get(forward?"target_segments":"source_segments").toString(), new TypeReference<List<SemanticAlignmentClient.Sentence>>() {});
                if(a==null||b==null||a.isEmpty()||b.isEmpty()) return Optional.empty();
                passages.add(new Passage(a,b));
            }
        } catch(com.fasterxml.jackson.core.JsonProcessingException e) { return Optional.empty(); }
        // Equality checks IDs, exact text, order, coverage and duplicate/missing batches.
        if(!passages.stream().flatMap(p->p.source().stream()).toList().equals(left)
                || !passages.stream().flatMap(p->p.target().stream()).toList().equals(right)) return Optional.empty();
        return Optional.of(List.copyOf(passages));
    }
}
