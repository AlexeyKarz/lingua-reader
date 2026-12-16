package com.example.reader.ingestion;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Review hints only: short dialogue, names and verse must never be silently discarded. */
@Component
public class ExtractionDiagnostics {
    public record Row(long id, String text, long paragraph, long chapter, String speaker) {}
    public record Finding(long segmentId, String rule, String text, String explanation, String previousText, String nextText) {}
    public record Report(long editionId, int sentences, int warningCount, Map<String,Integer> counts,
                         List<Finding> findings, boolean truncated) {}
    private final JdbcTemplate db;
    public ExtractionDiagnostics(JdbcTemplate db) { this.db=db; }

    public Report inspect(long edition) {
        var metadata=db.queryForMap("select lang,format from edition where id=?",edition);
        var rows=db.query("""
            select s.id,s.text,s.parent_id,p.parent_id,s.speaker from segment s
            left join segment p on p.id=s.parent_id where s.edition_id=? and s.level='sentence' order by s.id
            """,(r,n)->new Row(r.getLong(1),r.getString(2),r.getLong(3),r.getLong(4),r.getString(5)),edition);
        return inspect(edition,Objects.toString(metadata.get("lang"),""),Objects.toString(metadata.get("format"),""),rows);
    }

    static Report inspect(long edition,String lang,String format,List<Row> rows) {
        var findings=new ArrayList<Finding>(); var counts=new LinkedHashMap<String,Integer>();
        boolean pdf=format.startsWith("pdf"), play=format.contains("play");
        var chapterStarts=new HashSet<Long>(); var starts=new HashSet<Long>(); var repetitions=new HashMap<String,Integer>();
        for(var row:rows) if(chapterStarts.add(row.chapter())) {
            starts.add(row.id()); repetitions.merge(row.text().strip().toLowerCase(Locale.ROOT),1,Integer::sum);
        }
        Row previous=null;
        for(var row:rows) {
            String text=row.text().strip();
            long letters=text.codePoints().filter(Character::isLetter).count();
            long symbols=text.codePoints().filter(c->!Character.isLetterOrDigit(c)&&!Character.isWhitespace(c)
                    && ".,;:!?—–-\"'«»“”‘’()…[]".indexOf(c)<0).count();
            if(text.contains("\uFFFD") || text.codePoints().anyMatch(c->Character.isISOControl(c)&&!Character.isWhitespace(c)))
                add(findings,counts,row,"encoding_damage","Replacement/control character; compare with the original file.");
            if(!text.isEmpty() && text.codePoints().noneMatch(Character::isLetterOrDigit))
                add(findings,counts,row,"punctuation_fragment","Standalone punctuation or ornament; review its neighbouring sentence.");
            if(pdf && symbols>=2 && symbols>=letters)
                add(findings,counts,row,"possible_ocr_debris","Unusual symbol density; may be OCR debris, a formula or an ornament.");
            if(pdf && "el".equals(lang) && letters>0 && letters<=15 && text.matches("[A-Za-z\\s\\p{Punct}]+"))
                add(findings,counts,row,"unexpected_script","Short Latin-only fragment in Greek PDF; may be a name or OCR debris.");
            if(pdf && !play && starts.contains(row.id()) && text.length()<120
                    && repetitions.getOrDefault(text.toLowerCase(Locale.ROOT),0)>=3)
                add(findings,counts,row,"repeated_page_opening","Repeated chapter/page opening; check for running headers (refrains may be valid).");
            if(pdf && !play && previous!=null && previous.chapter()!=row.chapter() && row.speaker()==null
                    && !previous.text().isBlank() && !text.isEmpty()
                    && Character.isLetter(previous.text().strip().codePointBefore(previous.text().strip().length()))
                    && Character.isLowerCase(text.codePointAt(0)))
                add(findings,counts,row,"possible_boundary_split","Lowercase continuation across a chapter/page boundary; inspect the preceding sentence.");
            if(text.length()>1500) add(findings,counts,row,"long_sentence","Long segment; review splitting. The semantic worker uses token windows, not silent truncation.");
            previous=row;
        }
        var index=new HashMap<Long,Integer>();for(int i=0;i<rows.size();i++) index.put(rows.get(i).id(),i);
        var priority=List.of("encoding_damage","possible_ocr_debris","unexpected_script","repeated_page_opening",
                "long_sentence","possible_boundary_split","punctuation_fragment");
        var selected=findings.stream().sorted(Comparator.comparingInt(f->priority.indexOf(f.rule()))).limit(200).map(f->{
            int i=index.get(f.segmentId());return new Finding(f.segmentId(),f.rule(),f.text(),f.explanation(),
                    i>0?rows.get(i-1).text():null,i+1<rows.size()?rows.get(i+1).text():null);
        }).toList();
        return new Report(edition,rows.size(),findings.size(),counts,selected,findings.size()>selected.size());
    }
    private static void add(List<Finding> findings,Map<String,Integer> counts,Row row,String rule,String explanation) {
        counts.merge(rule,1,Integer::sum);
        findings.add(new Finding(row.id(),rule,row.text(),explanation,null,null));
    }
}
