package com.walter.library;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("dev")
@SpringBootTest(properties = {
    "library.jwt-secret=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
    "library.resend-key=",
    "spring.jpa.hibernate.ddl-auto=validate"
})
@AutoConfigureMockMvc
class OpenApiIntegrationTest {
    @Autowired MockMvc mvc;

    @Test
    void documentsPublicAndProtectedRoutesWithoutOpeningTheApi() throws Exception {
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().isOk());
        mvc.perform(get("/v3/api-docs/swagger-config")).andExpect(status().isOk());
        mvc.perform(get("/v3/api-docs"))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.info.title").value("SuperLibrary API"))
            .andExpect(jsonPath("$.components.securitySchemes.JWT.scheme").value("bearer"))
            .andExpect(jsonPath("$.paths['/api/v1/health'].get.security").doesNotExist())
            .andExpect(jsonPath("$.paths['/api/v1/auth/login'].post.security").doesNotExist())
            .andExpect(jsonPath("$.paths['/api/v1/auth/refresh'].post.parameters[0].name").value("X-XSRF-TOKEN"))
            .andExpect(jsonPath("$.paths['/api/v1/loans/me'].get.security[0].JWT").isArray())
            .andExpect(jsonPath("$.paths['/api/v1/admin/users'].get.responses['403']").exists());
        mvc.perform(get("/api/v1/admin/users")).andExpect(status().isUnauthorized());
    }
}
