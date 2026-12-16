package com.example.reader.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.*;
import java.util.concurrent.Executor;

/** Prepare in a rolled-back transaction, publish atomically, retain exact rollback snapshots. */
@Service
@DependsOn("databaseSchemaInitializer")
public class ReprocessingService {
    public record Request(long sourceId, long targetId, String mode, List<Long> editionIds,
                          Long regenerateId, boolean confirmPaid, boolean ocrCleanup, String model,
                          Map<Long, String> replacementFiles, String sourceStart, String targetStart) {}
    private record PreviewSample(Set<String> source,Set<String> target,double score) {}
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Executor executor;
    private final IngestionFacade ingestion;
    private final LiteraryEditionGenerationService generation;
    private final SemanticAlignmentClient alignment;
    private final ResourceLoader resources;
    private final IngestionUploadStorage uploads;
    private final TranslationPassages passages;
    private final ExtractionDiagnostics diagnostics;

    public ReprocessingService(JdbcTemplate db, ObjectMapper json, PlatformTransactionManager transactions,
            @Qualifier("ingestionTaskExecutor") Executor executor, IngestionFacade ingestion,
            LiteraryEditionGenerationService generation, SemanticAlignmentClient alignment,
            ResourceLoader resources, IngestionUploadStorage uploads, TranslationPassages passages,
            ExtractionDiagnostics diagnostics) {
        this.db=db; this.json=json; this.tx=new TransactionTemplate(transactions); this.executor=executor;
        this.tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.ingestion=ingestion; this.generation=generation; this.alignment=alignment; this.resources=resources; this.uploads=uploads;
        this.passages=passages; this.diagnostics=diagnostics;
    }

    @PostConstruct
    void initialize() {
        db.execute("""
            create table if not exists ingestion_reprocess (
              id bigserial primary key, work_id bigint not null references work(id) on delete cascade,
              status text not null, request jsonb not null, before_state jsonb, candidate jsonb,
              fingerprint text, applied_fingerprint text, preview jsonb, error text,
              created_at timestamptz not null default now(), updated_at timestamptz not null default now()
            )
            """);
        db.execute("alter table ingestion_reprocess add column if not exists comparison jsonb");
        db.update("update ingestion_reprocess set status='FAILED', error='Interrupted by application restart; current books unchanged' where status in ('PENDING','RUNNING')");
    }

    public Map<String,Object> options() {
        var editions = db.queryForList("""
            select e.id, e.work_id as "workId", w.title, e.lang, e.translator, e.format, e.cefr_level as "cefrLevel",
                   e.source_uri as "sourceUri" from edition e join work w on w.id=e.work_id
            where exists(select 1 from segment s where s.edition_id=e.id and s.level='sentence') order by w.title,e.id
            """);
        for (var edition : editions) {
            String uri = Objects.toString(edition.remove("sourceUri"), "");
            boolean generated = uri.startsWith("ai-literary://");
            edition.put("generated", generated);
            edition.put("fileAvailable", !generated && available(uri));
        }
        return Map.of("enabled", alignment.enabled(), "editions", editions);
    }

    public List<Map<String,Object>> history() {
        return db.queryForList("""
            select r.id,r.status,r.request,r.error,r.created_at as "createdAt",w.title
            from ingestion_reprocess r join work w on w.id=r.work_id order by r.id desc limit 30
            """).stream().map(this::decodeColumns).toList();
    }

    public Map<String,Object> get(long id) {
        var rows=db.queryForList("select r.id,r.status,r.request,r.preview,r.error,w.title from ingestion_reprocess r join work w on w.id=r.work_id where r.id=?",id);
        if(rows.isEmpty()) throw new IllegalArgumentException("Reprocessing job not found");
        return decodeColumns(rows.getFirst());
    }

    public ExtractionDiagnostics.Report diagnostics(long edition) { return diagnostics.inspect(edition); }

    private Map<String,Object> decodeColumns(Map<String,Object> row) {
        for(String key:List.of("request","preview")) if(row.get(key)!=null) row.put(key, tree(row.get(key).toString()));
        return row;
    }

    public long start(Request request) {
        if(request==null) throw new IllegalArgumentException("Request required");
        if(!alignment.enabled()) throw new IllegalArgumentException("Enable the semantic alignment worker (MLR_ALIGNMENT_URL) before reprocessing");
        var source=edition(request.sourceId()); var target=edition(request.targetId());
        if(!source.get("work_id").equals(target.get("work_id")) || source.get("lang").equals(target.get("lang")))
            throw new IllegalArgumentException("Choose two editions of the same work in different languages");
        if(!Set.of("alignment","extraction","regenerate").contains(Objects.toString(request.mode(),"")))
            throw new IllegalArgumentException("Choose alignment, extraction or regenerate");
        var changed=changed(request);
        if(!Set.of(request.sourceId(),request.targetId()).containsAll(changed))
            throw new IllegalArgumentException("Only editions in the selected pair can be reprocessed");
        if(!request.mode().equals("alignment") && changed.isEmpty()) throw new IllegalArgumentException("Select an edition to reprocess");
        if(request.mode().equals("regenerate") && !request.confirmPaid() || request.ocrCleanup() && !request.confirmPaid())
            throw new IllegalArgumentException("Explicit confirmation of paid AI requests is required");
        for(long id:changed) {
            var e=edition(id);
            boolean ai=Objects.toString(e.get("source_uri"),"").startsWith("ai-literary://");
            if(request.mode().equals("regenerate") != ai)
                throw new IllegalArgumentException(ai ? "Use Regenerate AI translation for generated editions" : "Regeneration requires an AI edition");
            if(!ai && !available(file(request,e))) throw new IllegalArgumentException("Source file is missing for "+e.get("lang")+"; attach it again");
        }
        long work=((Number)source.get("work_id")).longValue();
        long id=db.queryForObject("insert into ingestion_reprocess(work_id,status,request) values (?,'PENDING',?::jsonb) returning id",
                Long.class,work,write(request));
        try { executor.execute(() -> prepare(id,request,work)); }
        catch(RuntimeException error) { fail(id,error); throw error; }
        return id;
    }

    private List<Long> changed(Request request) {
        return switch(request.mode()) {
            case "extraction" -> request.editionIds()==null ? List.of() : request.editionIds().stream().distinct().toList();
            case "regenerate" -> request.regenerateId()==null ? List.of() : List.of(request.regenerateId());
            default -> List.of();
        };
    }

    private void prepare(long id, Request request, long work) {
        db.update("update ingestion_reprocess set status='RUNNING',updated_at=now() where id=?",id);
        try {
            var result=tx.execute(status -> {
                try {
                    lock(work);
                    var changed=changed(request);
                    String fingerprint=fingerprint(work), before=snapshot(work,changed);
                    Object oldPreview=preview(request);
                    var impacted=new HashSet<>(changed);
                    if(request.sourceStart()!=null&&!request.sourceStart().isBlank()) impacted.add(request.sourceId());
                    if(request.targetStart()!=null&&!request.targetStart().isBlank()) impacted.add(request.targetId());
                    // Capture all impacted pairs before deleting any content; rebuild shared editions too.
                    var pairs=db.queryForList("select distinct least(edition_src_id,edition_tgt_id) as a,greatest(edition_src_id,edition_tgt_id) as b from alignment where work_id=?",work);
                    var targets=new LinkedHashMap<String,long[]>();
                    targets.put("selected",new long[]{request.sourceId(),request.targetId()});
                    for(var pair:pairs) {
                        long a=((Number)pair.get("a")).longValue(), b=((Number)pair.get("b")).longValue();
                        if((impacted.contains(a)||impacted.contains(b)) && !(Set.of(a,b).equals(Set.of(request.sourceId(),request.targetId()))))
                            targets.put(a+":"+b,new long[]{a,b});
                    }
                    var comparisonBefore=targets.values().stream().map(pair->comparison(pair[0],pair[1])).toList();
                    if(!changed.contains(request.sourceId())) setStart(request.sourceId(),request.sourceStart());
                    if(!changed.contains(request.targetId())) setStart(request.targetId(),request.targetStart());
                    if(request.mode().equals("extraction")) for(long editionId:changed) extract(request,editionId);
                    if(request.mode().equals("regenerate")) regenerate(request);
                    setStart(request.sourceId(),request.sourceStart()); setStart(request.targetId(),request.targetStart());
                    for(long editionId:changed) embed(editionId);
                    var strategies=new ArrayList<String>();
                    for(long[] pair:targets.values()) strategies.add(realign(work,pair[0],pair[1]));
                    String candidate=snapshot(work,changed);
                    var comparisonAfter=targets.values().stream().map(pair->comparison(pair[0],pair[1])).toList();
                    var overview=Map.of("before",oldPreview,"after",preview(request),"pairsRebuilt",targets.size(),"strategies",strategies,
                            "textChanged",!changed.isEmpty(),"note","Preview shows the first 12 groups. More matches do not guarantee better alignment; download the full comparison before applying. Reading positions may shift after re-extraction.");
                    status.setRollbackOnly(); // Staged content must never become visible before explicit Apply.
                    return Map.of("before",before,"candidate",candidate,"fingerprint",fingerprint,"preview",write(overview),
                            "comparison",write(Map.of("before",comparisonBefore,"after",comparisonAfter)));
                } catch(Exception error) { throw new IllegalStateException(error.getMessage(),error); }
            });
            db.update("""
                update ingestion_reprocess set status='READY',before_state=?::jsonb,candidate=?::jsonb,
                  fingerprint=?,preview=?::jsonb,comparison=?::jsonb,updated_at=now() where id=?
                """,result.get("before"),result.get("candidate"),result.get("fingerprint"),result.get("preview"),result.get("comparison"),id);
        } catch(Exception error) { fail(id,error); }
    }

    private void extract(Request request,long id) throws Exception {
        var e=edition(id); var w=db.queryForMap("select * from work where id=?",e.get("work_id"));
        String oldStart=bodyStartText(id), uri=file(request,e);
        passages.invalidate(id);
        db.update("delete from segment where edition_id=?",id);
        db.update("update edition set source_uri=?,body_start_segment_id=null where id=?",uri,id);
        var result=ingestion.ingest(new IngestionRequest((String)w.get("title"),(String)e.get("lang"),uri,
                (Integer)e.get("year"),(String)e.get("publisher"),(String)e.get("translator"),(String)w.get("author"),
                (String)w.get("description"),(String)w.get("original_lang"),Objects.toString(e.get("format"),"").contains("play")?"play":"prose",
                false,List.of(),request.ocrCleanup(),request.model()),null);
        if(result.editionId()!=id) throw new IllegalStateException("Re-extraction resolved a different edition; nothing was applied");
        boolean play=Objects.toString(e.get("format"),"").contains("play");
        String format=uri.toLowerCase(Locale.ROOT).endsWith(".pdf")
                ? (request.ocrCleanup()?"pdf-ocr-ai-":"pdf-")+(play?"play":"prose")
                : uri.toLowerCase(Locale.ROOT).endsWith(".txt") ? "text-"+(play?"play":"prose") : play?"epub-play":"epub3";
        db.update("update edition set format=? where id=?",format,id);
        String explicit=id==request.sourceId()?request.sourceStart():request.targetStart();
        if(explicit==null||explicit.isBlank()) setStart(id,oldStart);
    }

    private void regenerate(Request request) throws Exception {
        long target=request.regenerateId(), source=target==request.sourceId()?request.targetId():request.sourceId();
        var e=edition(target); var s=edition(source); var w=db.queryForMap("select * from work where id=?",e.get("work_id"));
        String expected="ai-literary://"+s.get("lang")+"/";
        if(!Objects.toString(e.get("source_uri"),"").startsWith(expected))
            throw new IllegalArgumentException("Choose the original generation source as the other edition");
        generation.regenerate(new GenerateLiteraryEditionRequest((String)w.get("title"),(String)s.get("lang"),(String)e.get("lang"),
                (Integer)e.get("year"),(String)e.get("publisher"),(String)e.get("translator"),true,true,
                250000,1800,600,request.model(),(String)e.get("cefr_level")),source,target);
    }

    private void embed(long edition) throws Exception {
        var sentences=sentences(edition,false);
        for(int start=0;start<sentences.size();) {
            int end=start, chars=0;
            while(end<sentences.size() && end-start<64 && chars+sentences.get(end).text().length()<=30000)
                chars+=sentences.get(end++).text().length();
            if(end==start) throw new IllegalArgumentException("A sentence exceeds the embedding batch limit; review extraction");
            var batch=sentences.subList(start,end); var vectors=alignment.embed(batch,(String)edition(edition).get("lang"));
            for(int i=0;i<batch.size();i++) db.update("insert into embedding(segment_id,model,vec) values (?,?,?::vector)",
                    batch.get(i).id(),vectors.model(),write(vectors.vectors().get(i)));
            start=end;
        }
    }

    private String realign(long work,long source,long target) throws Exception {
        var left=sentences(source,true); var right=sentences(target,true);
        String sourceLang=(String)edition(source).get("lang"),targetLang=(String)edition(target).get("lang");
        var known=passages.matching(source,target,left,right);
        SemanticAlignmentClient.Response response;
        if(known.isPresent()) {
            var groups=new ArrayList<SemanticAlignmentClient.Group>(); String normalization=null;
            for(var passage:known.get()) {
                var part=alignment.align(passage.source(),passage.target(),sourceLang,targetLang);
                SemanticAlignmentClient.validate(part,passage.source(),passage.target());
                if(normalization!=null&&!normalization.equals(part.normalization())) throw new IllegalStateException("Worker normalization changed during preparation");
                normalization=part.normalization(); groups.addAll(part.groups());
            }
            response=new SemanticAlignmentClient.Response("semantic-book-v1",normalization,groups);
        } else response=alignment.alignBook(left,right,sourceLang,targetLang);
        SemanticAlignmentClient.validate(response,left,right,"semantic-book-v1");
        if(response.groups().stream().noneMatch(g -> !g.source().isEmpty()&&!g.target().isEmpty()))
            throw new IllegalArgumentException("No reliable matches found; current alignment is unchanged");
        db.update("delete from alignment where work_id=? and ((edition_src_id=? and edition_tgt_id=?) or (edition_src_id=? and edition_tgt_id=?))",
                work,source,target,target,source);
        for(var group:response.groups()) {
            UUID uuid=UUID.randomUUID();
            for(long a:group.source()) for(long b:group.target()) db.update("""
                insert into alignment(work_id,edition_src_id,edition_tgt_id,left_segment_id,right_segment_id,method,score,group_id)
                values (?,?,?,?,?,?,?,?)
                """,work,source,target,a,b,(known.isPresent()?"reprocess-passages-v1-":"reprocess-book-v1-")+response.normalization(),group.score(),uuid);
        }
        return "#"+source+" ↔ #"+target+": "+(known.isPresent()?"verified translation passages":"whole-book experimental (no complete, unchanged passage provenance)");
    }

    public void apply(long id,boolean rollback) {
        // READ COMMITTED: after acquiring publication locks, inspect the latest committed state.
        new TransactionTemplate(Objects.requireNonNull(tx.getTransactionManager())).executeWithoutResult(status -> {
            var row=db.queryForMap("select * from ingestion_reprocess where id=? for update",id);
            long work=((Number)row.get("work_id")).longValue(); lock(work);
            // Brief publication lock also protects against legacy CLI writers that do not use the work lock.
            db.execute("lock table edition,segment,embedding,alignment,translation_passage in share row exclusive mode");
            if(!Objects.equals(row.get("status"),rollback?"APPLIED":"READY")) throw new IllegalArgumentException("Job is not ready for this action");
            if(!fingerprint(work).equals(row.get(rollback?"applied_fingerprint":"fingerprint")))
                throw new IllegalArgumentException("This work changed since the preview/application. Prepare a fresh run; no content was replaced.");
            Request request=read(row.get("request").toString(),Request.class);
            restore(work,changed(request),row.get(rollback?"before_state":"candidate").toString());
            db.update("update ingestion_reprocess set status=?,applied_fingerprint=?,updated_at=now() where id=?",
                    rollback?"ROLLED_BACK":"APPLIED",fingerprint(work),id);
        });
    }

    private void restore(long work,List<Long> changed,String snapshot) {
        db.update("delete from alignment where work_id=?",work);
        db.update("delete from translation_passage where work_id=?",work);
        for(long id:changed) db.update("delete from segment where edition_id=?",id);
        // All parents and children are inserted in one statement; FK checks see the complete tree.
        for(String table:List.of("segment","embedding")) db.update("insert into "+table+
                " select * from jsonb_populate_recordset(null::"+table+", ?::jsonb->'"+table+"')",snapshot);
        db.update("""
            update edition e set source_uri=s.source_uri,format=s.format,body_start_segment_id=s.body_start_segment_id,
              publisher=s.publisher,translator=s.translator,year=s.year,cefr_level=s.cefr_level
            from jsonb_populate_recordset(null::edition,?::jsonb->'edition') s where e.id=s.id
            """,snapshot);
        db.update("insert into alignment select * from jsonb_populate_recordset(null::alignment,?::jsonb->'alignment')",snapshot);
        db.update("insert into translation_passage select * from jsonb_populate_recordset(null::translation_passage,coalesce(?::jsonb->'translation_passage','[]'::jsonb))",snapshot);
    }

    private String snapshot(long work,List<Long> changed) {
        // Edition metadata includes body starts even for alignment-only runs; segment snapshots only for changed editions.
        String ids=changed.isEmpty()?"-1":String.join(",",changed.stream().map(String::valueOf).toList());
        return db.queryForObject("""
            select jsonb_build_object(
              'edition',(select coalesce(jsonb_agg(to_jsonb(e) order by id),'[]') from edition e where work_id=?),
              'segment',(select coalesce(jsonb_agg(to_jsonb(s) order by id),'[]') from segment s where edition_id in (%s)),
              'embedding',(select coalesce(jsonb_agg(to_jsonb(b) order by segment_id),'[]') from embedding b
                join segment s on s.id=b.segment_id where s.edition_id in (%s)),
              'translation_passage',(select coalesce(jsonb_agg(to_jsonb(p) order by id),'[]') from translation_passage p where work_id=?),
              'alignment',(select coalesce(jsonb_agg(to_jsonb(a) order by id),'[]') from alignment a where work_id=?))::text
            """.formatted(ids,ids),String.class,work,work,work);
    }

    private String fingerprint(long work) {
        return db.queryForObject("""
            select md5(
              coalesce((select string_agg(md5(to_jsonb(e)::text),',' order by e.id) from edition e where e.work_id=?),'') ||
              coalesce((select string_agg(md5(to_jsonb(s)::text),',' order by s.id) from segment s join edition e on e.id=s.edition_id where e.work_id=?),'') ||
              coalesce((select string_agg(md5(to_jsonb(b)::text),',' order by b.segment_id) from embedding b join segment s on s.id=b.segment_id join edition e on e.id=s.edition_id where e.work_id=?),'') ||
              coalesce((select string_agg(md5(to_jsonb(a)::text),',' order by a.id) from alignment a where a.work_id=?),'') ||
              coalesce((select string_agg(md5(to_jsonb(p)::text),',' order by p.id) from translation_passage p where p.work_id=?),''))
            """,String.class,work,work,work,work,work);
    }

    private Map<String,Object> preview(Request request) {
        long a=request.sourceId(),b=request.targetId();
        var left=sentences(a,true);var right=sentences(b,true);
        var links=db.queryForList("""
            select case when edition_src_id=? then left_segment_id else right_segment_id end as l,
                   case when edition_src_id=? then right_segment_id else left_segment_id end as r,
                   coalesce(group_id::text,id::text) as g,score
            from alignment where (edition_src_id=? and edition_tgt_id=?) or (edition_src_id=? and edition_tgt_id=?) order by id
            """,a,a,a,b,b,a);
        Map<Long,String> texts=new HashMap<>();left.forEach(s->texts.put(s.id(),s.text()));right.forEach(s->texts.put(s.id(),s.text()));
        Set<Long> matchedLeft=new HashSet<>(),matchedRight=new HashSet<>();
        Map<String,PreviewSample> samples=new LinkedHashMap<>();
        for(var link:links) {
            long l=((Number)link.get("l")).longValue(),r=((Number)link.get("r")).longValue();
            if(!texts.containsKey(l)||!texts.containsKey(r)) continue;
            matchedLeft.add(l);matchedRight.add(r);
            String key=link.get("g").toString();
            if(samples.containsKey(key)||samples.size()<12) {
                var sample=samples.computeIfAbsent(key,k->new PreviewSample(new LinkedHashSet<>(),new LinkedHashSet<>(),((Number)link.get("score")).doubleValue()));
                sample.source().add(texts.get(l));sample.target().add(texts.get(r));
            }
        }
        return Map.of("sourceSentences",left.size(),"targetSentences",right.size(),"sourceMatched",matchedLeft.size(),
                "targetMatched",matchedRight.size(),"samples",samples.values(),"diagnostics",List.of(diagnostics.inspect(a),diagnostics.inspect(b)));
    }

    private Map<String,Object> comparison(long source,long target) {
        var links=db.queryForList("""
            select case when edition_src_id=? then left_segment_id else right_segment_id end as l,
                   case when edition_src_id=? then right_segment_id else left_segment_id end as r
            from alignment where (edition_src_id=? and edition_tgt_id=?) or (edition_src_id=? and edition_tgt_id=?) order by id
            """,source,source,source,target,target,source);
        return Map.of("sourceId",source,"targetId",target,"source",sentences(source,true),"target",sentences(target,true),"links",links);
    }

    public String comparisonHtml(long id) {
        var rows=db.queryForList("select comparison::text from ingestion_reprocess where id=? and comparison is not null",String.class,id);
        if(rows.isEmpty()) throw new IllegalArgumentException("Full comparison is not available for this run");
        var report=tree(rows.getFirst());
        var html=new StringBuilder("""
            <!doctype html><html lang="en"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>MLR reprocessing comparison</title><style>
            body{font:17px/1.6 system-ui;max-width:1400px;margin:32px auto;padding:0 20px;color:#252525;background:#fafafa}
            table{width:100%;border-collapse:collapse;table-layout:fixed}td,th{border:1px solid #ccc;padding:12px;vertical-align:top;overflow-wrap:anywhere}
            details{margin:24px 0}summary{cursor:pointer;font-weight:bold}small{color:#666}
            </style><h1>Reprocessing comparison</h1><p>Full stored text and matches at preparation time. No scripts or external resources.
            Compare before and after for each affected pair. More coverage does not guarantee better matches.</p>
            """);
        html.append("<p>Run #").append(id).append("</p>");
        for(String phase:List.of("before","after")) {
            html.append("<h2>").append(phase.equals("before")?"Before":"Prepared replacement").append("</h2>");
            for(var pair:report.path(phase)) {
                Map<Long,String> targetText=new LinkedHashMap<>();
                pair.path("target").forEach(s->targetText.put(s.path("id").asLong(),s.path("text").asText()));
                Map<Long,SortedSet<Long>> links=new HashMap<>();Set<Long> matched=new HashSet<>();
                for(var link:pair.path("links")) {
                    links.computeIfAbsent(link.path("l").asLong(),key->new TreeSet<>()).add(link.path("r").asLong());
                    matched.add(link.path("r").asLong());
                }
                html.append("<details><summary>Editions #").append(pair.path("sourceId").asLong()).append(" ↔ #")
                        .append(pair.path("targetId").asLong()).append("</summary><table><tr><th>First edition</th><th>Matched counterpart</th></tr>");
                for(var sentence:pair.path("source")) {
                    html.append("<tr><td><small>#").append(sentence.path("id").asLong()).append("</small><br>").append(escape(sentence.path("text").asText())).append("</td><td>");
                    var matches=links.getOrDefault(sentence.path("id").asLong(),new TreeSet<>());
                    if(matches.isEmpty()) html.append("<em>Unmatched</em>");
                    for(long target:matches) if(targetText.containsKey(target)) html.append("<p><small>#").append(target).append("</small><br>").append(escape(targetText.get(target))).append("</p>");
                    html.append("</td></tr>");
                }
                html.append("</table><h3>Unmatched counterpart sentences</h3>");
                targetText.forEach((key,text)->{if(!matched.contains(key)) html.append("<p><small>#").append(key).append("</small> ").append(escape(text)).append("</p>");});
                html.append("</details>");
            }
        }
        return html.append("</html>").toString();
    }
    private static String escape(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&#39;");
    }

    private List<SemanticAlignmentClient.Sentence> sentences(long id,boolean bodyOnly) {
        return db.query("""
            select s.id,s.text from segment s join edition e on e.id=s.edition_id
            where e.id=? and s.level='sentence' and (not ? or e.body_start_segment_id is null or s.id>=e.body_start_segment_id) order by s.id
            """,(rs,row)->new SemanticAlignmentClient.Sentence(rs.getLong(1),rs.getString(2)),id,bodyOnly);
    }

    private String bodyStartText(long id) {
        var values=db.queryForList("select s.text from edition e join segment s on s.id=e.body_start_segment_id where e.id=?",String.class,id);
        return values.isEmpty()?null:values.getFirst();
    }
    private void setStart(long id,String text) {
        if(text==null||text.isBlank()) return;
        var ids=db.queryForList("select id from segment where edition_id=? and level='sentence' and strpos(text,?)>0 order by id",Long.class,id,text.trim());
        if(ids.size()!=1) throw new IllegalArgumentException("Body start must match exactly one sentence in edition "+id+"; specify a unique Starts at fragment");
        db.update("update edition set body_start_segment_id=? where id=?",ids.getFirst(),id);
    }
    private String file(Request request,Map<String,Object> edition) {
        String replacement=request.replacementFiles()==null?null:request.replacementFiles().get(((Number)edition.get("id")).longValue());
        if(replacement!=null && !uploads.owns(replacement)) throw new IllegalArgumentException("Replacement must be uploaded through this application");
        return replacement!=null?replacement:Objects.toString(edition.get("source_uri"),"");
    }
    private boolean available(String uri) {
        if(!(uri.startsWith("file:")||uri.startsWith("classpath:")||uri.startsWith("/"))) return false;
        try { return resources.getResource(uri.startsWith("/")?"file:"+uri:uri).exists(); } catch(Exception ignored) {return false;}
    }
    private Map<String,Object> edition(long id) { return db.queryForMap("select * from edition where id=?",id); }
    private void lock(long work) { db.queryForObject("select id from work where id=? for update",Long.class,work); }
    private void fail(long id,Exception error) { db.update("update ingestion_reprocess set status='FAILED',error=?,updated_at=now() where id=?",Objects.toString(error.getMessage(),"Reprocessing failed"),id); }
    private String write(Object value) { try{return json.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);} }
    private JsonNode tree(String value) { return read(value,JsonNode.class); }
    private <T> T read(String value,Class<T> type) { try{return json.readValue(value,type);}catch(Exception e){throw new IllegalStateException(e);} }
}
