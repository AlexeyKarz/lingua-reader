package com.example.reader.ingestion;

import com.example.reader.metrics.AdminAuditService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/admin/ingest/reprocess")
public class ReprocessingController {
    private final ReprocessingService service;
    private final IngestionUploadStorage uploads;
    private final AdminAuditService audit;
    public ReprocessingController(ReprocessingService service,IngestionUploadStorage uploads,AdminAuditService audit) {
        this.service=service;this.uploads=uploads;this.audit=audit;
    }
    @GetMapping("/options") public Map<String,Object> options() {return service.options();}
    @GetMapping("/diagnostics/{edition}") public ExtractionDiagnostics.Report diagnostics(@PathVariable long edition) {return service.diagnostics(edition);}
    @GetMapping public List<Map<String,Object>> history() {return service.history();}
    @GetMapping("/{id}") public Map<String,Object> get(@PathVariable long id) {return service.get(id);}
    @GetMapping("/{id}/comparison") public ResponseEntity<String> comparison(@PathVariable long id) {
        return ResponseEntity.ok().contentType(MediaType.TEXT_HTML)
                .header("Content-Disposition","attachment; filename=mlr-reprocessing-"+id+".html")
                .header("Cache-Control","no-store")
                .body(service.comparisonHtml(id));
    }
    @PostMapping @ResponseStatus(HttpStatus.ACCEPTED)
    public Map<String,Object> start(@RequestBody ReprocessingService.Request body,Authentication user,HttpServletRequest request) {
        long id=service.start(body);
        audit.record("reprocessing_prepared",user,request,"ingestion_reprocess",String.valueOf(id),Map.of("mode",body.mode()));
        return Map.of("id",id,"status","PENDING");
    }
    @PostMapping("/{id}/apply") public void apply(@PathVariable long id,Authentication user,HttpServletRequest request) {
        service.apply(id,false);
        audit.record("reprocessing_applied",user,request,"ingestion_reprocess",String.valueOf(id),Map.of());
    }
    @PostMapping("/{id}/rollback") public void rollback(@PathVariable long id,Authentication user,HttpServletRequest request) {
        service.apply(id,true);
        audit.record("reprocessing_rolled_back",user,request,"ingestion_reprocess",String.valueOf(id),Map.of());
    }
    @PostMapping(value="/file",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Map<String,String> file(@RequestPart("file") MultipartFile file) {
        return Map.of("fileSpec",uploads.store(file,"reprocessing","", "prose"));
    }
}
