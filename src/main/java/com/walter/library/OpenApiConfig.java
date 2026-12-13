package com.walter.library;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("dev")
class OpenApiConfig {
    @Bean
    OpenAPI libraryApi() {
        return new OpenAPI()
            .info(new Info().title("SuperLibrary API").version("v1").description("""
                Biblioteca digital · Entorno de desarrollo

                Prueba **GET /api/v1/health** sin credenciales. Para las rutas privadas, inicia sesión
                con una cuenta verificada y pega solo el valor de `accessToken` en **Authorize**.
                Las operaciones se ejecutan sobre la base configurada y pueden modificar datos o enviar correos.

                La paginación empieza en `page=0`. Consulta `hasNext` para avanzar.
                Los errores de validación pueden incluir `detail` y `fields`.
                """))
            .components(new Components().addSecuritySchemes("JWT", new SecurityScheme()
                .type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT")));
    }

    @Bean
    OpenApiCustomizer accessRules() {
        return api -> api.getPaths().forEach((path, item) ->
            item.readOperations().forEach(operation -> describeAccess(path, operation)));
    }

    private static void describeAccess(String path, Operation operation) {
        if (operation.getRequestBody() != null) {
            error(operation, "400", "Datos de entrada inválidos");
        }
        if (path.equals("/api/v1/health")) {
            return;
        }
        if (path.startsWith("/api/v1/auth/")) {
            if (path.endsWith("/refresh") || path.endsWith("/logout")) {
                operation.setDescription("Usa el mismo navegador del login para conservar la cookie sl_refresh. "
                    + "Ejecuta GET /api/v1/auth/csrf y copia token en X-XSRF-TOKEN.");
                operation.addParametersItem(new HeaderParameter().name("X-XSRF-TOKEN")
                    .required(true).schema(new StringSchema()));
                error(operation, "403", "Token CSRF ausente o inválido");
            }
            if (path.endsWith("/login") || path.endsWith("/refresh")) {
                error(operation, "401", "Credenciales o sesión inválidas");
            }
            return;
        }
        operation.addSecurityItem(new SecurityRequirement().addList("JWT"));
        error(operation, "401", "JWT ausente, inválido o sesión revocada");
        if (path.startsWith("/api/v1/catalog/")) {
            operation.setDescription("Cualquier cuenta autenticada. Proveedores: open-library y gutendex. "
                + "En búsqueda, usa q y elige field entre all, title, author e isbn.");
        } else {
            String role = path.startsWith("/api/v1/admin/") ? "ADMIN" : "READER";
            operation.setDescription("Requiere el rol **" + role + "**.");
            error(operation, "403", "El rol de la cuenta no permite esta operación");
        }
        if (path.contains("{id}")) {
            error(operation, "404", "Recurso no encontrado");
        }
    }

    private static void error(Operation operation, String status, String detail) {
        operation.getResponses().putIfAbsent(status, new ApiResponse().description(detail));
    }
}
