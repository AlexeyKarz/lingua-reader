package com.example.reader.ingestion;

import com.example.reader.auth.ApiTokenService;
import com.example.reader.common.ApiErrorHandler;
import com.example.reader.metrics.AdminAuditService;
import com.example.reader.security.AdminAccessProperties;
import com.example.reader.security.AdminApiInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup;

class ReprocessingControllerTest {
    final ReprocessingService service=mock(ReprocessingService.class);
    final AdminAuditService audit=mock(AdminAuditService.class);
    MockMvc mvc() {
        var properties=new AdminAccessProperties();properties.setEnabled(true);properties.setToken("test-secret");
        return standaloneSetup(new ReprocessingController(service,mock(IngestionUploadStorage.class),audit))
                .addInterceptors(new AdminApiInterceptor(properties,mock(ApiTokenService.class)))
                .setControllerAdvice(new ApiErrorHandler()).build();
    }
    @Test void cannotInspectOrApplyWithoutAdminAccess() throws Exception {
        var mvc=mvc();
        mvc.perform(get("/api/admin/ingest/reprocess/5")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/ingest/reprocess/5/comparison")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/admin/ingest/reprocess/diagnostics/5")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/admin/ingest/reprocess/5/apply")).andExpect(status().isUnauthorized());
        verifyNoInteractions(service);
    }
    @Test void authorizedPreparationAndPublicationAreSeparateAuditedActions() throws Exception {
        when(service.start(any())).thenReturn(5L);
        var mvc=mvc();
        mvc.perform(post("/api/admin/ingest/reprocess").header("Authorization","Bearer test-secret")
                .contentType(MediaType.APPLICATION_JSON).content("{\"sourceId\":1,\"targetId\":2,\"mode\":\"alignment\"}"))
                .andExpect(status().isAccepted()).andExpect(jsonPath("id").value(5));
        verify(service,never()).apply(anyLong(),anyBoolean());
        mvc.perform(post("/api/admin/ingest/reprocess/5/apply").header("Authorization","Bearer test-secret")).andExpect(status().isOk());
        verify(service).apply(5,false);
        verify(audit).record(eq("reprocessing_applied"),any(),any(),eq("ingestion_reprocess"),eq("5"),anyMap());
    }
}
