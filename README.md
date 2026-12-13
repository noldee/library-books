# SuperLibrary

API REST de una biblioteca digital para Java 21, Spring Boot 4.2 y PostgreSQL. La aplicación usa un monolito modular organizado por funcionalidad bajo `com.walter.library`.

## Arranque local

1. Instala un JDK 21 y comprueba el entorno con `java -version`, `javac -version` y `./mvnw -v`. Maven Wrapper descarga la versión de Maven declarada en el repositorio.
2. Crea una base PostgreSQL de desarrollo. Con Docker puedes levantar una local.

   ```bash
   docker run --rm --name superlibrary-db -p 127.0.0.1:5432:5432 \
     -e POSTGRES_DB=superlibrary -e POSTGRES_USER=superlibrary \
     -e POSTGRES_PASSWORD=superlibrary_local -d postgres:17-alpine
   ```

3. Copia `.env.example` a `.env`. Para la base local, usa `superlibrary` como usuario y `superlibrary_local` como contraseña. Genera el valor de `JWT_SECRET` con `openssl rand -base64 32`. Spring importa el archivo como propiedades y también acepta variables de entorno del proceso.
4. Ejecuta la aplicación y consulta el estado de la base.

   ```bash
   ./mvnw -Dspring-boot.run.profiles=dev spring-boot:run
   curl -fsS http://localhost:8080/api/v1/health
   ```

El perfil `dev` permite cookies en HTTP local y usa `ddl-auto=update`. La configuración base usa Flyway y `ddl-auto=validate`, con cookies seguras. Activa `dev` exclusivamente en desarrollo.

### Neon y esquema inicial

Para una rama de desarrollo de Neon, configura `DATABASE_URL` como `jdbc:postgresql://HOST/BASE?sslmode=require` y rellena usuario y contraseña por separado. Utiliza el host directo de Neon para las migraciones. La migración `V1__superlibrary.sql` crea el esquema inicial de una base vacía.

#### Si aparece `Found non-empty schema(s) "public" but no schema history table`

Flyway ha encontrado objetos en una base sin historial de migraciones. Mantén `DATABASE_ADOPT_LEGACY=false` para bases nuevas. Si quieres comenzar desde cero, usa una base vacía independiente.

Para conservar usuarios de la versión inicial, haz una copia de seguridad y prueba primero en una rama de Neon creada a partir de tus datos. En **Connect**, desactiva el pooling y usa el host directo de esa rama en tu `.env`. Conserva las credenciales correspondientes y configura `JWT_SECRET` antes de arrancar.

1. Ejecuta las consultas de [comprobación](scripts/check-legacy.sql) en esa misma base. El esquema original solo tenía la tabla `users` con `id, name, email, password, role, enabled, created_at` y sin correos duplicados al aplicar `lower(email)`. Compara los tipos con el inicio de [V1](src/main/resources/db/migration/V1__superlibrary.sql).
2. Si ya existen `email_verified`, `updated_at`, otras tablas o índices de V1, o hay duplicados, revisa las diferencias antes de migrar. V1 añade columnas y crea índices y tablas.
3. Si coincide, ejecuta una vez desde la raíz del proyecto en Linux o macOS.

   ```bash
   DATABASE_ADOPT_LEGACY=true ./mvnw spring-boot:run
   ```

4. Comprueba que Flyway registró la versión base 0 y aplicó V1, y verifica los usuarios conservados. Reinicia con `./mvnw spring-boot:run`. El valor temporal solo se aplica al primer comando. Repite en la base de destino únicamente después de validar la copia.

### Correo y primer administrador

Configura la API key de Resend en `RESEND_API_KEY` y verifica el dominio de envío para usar `notificaciones@superlibrary.online`. Sin clave o remitente, el registro, el reenvío y la recuperación responden 503. Las demás notificaciones esperan en la cola. Los enlaces de cuenta apuntan a `FRONTEND_URL/verify-email#token=...` y `FRONTEND_URL/reset-password#token=...`. El futuro cliente debe leer el fragmento y enviar el token en el cuerpo de la solicitud correspondiente. Para probar sin interfaz puedes copiar el token desde un correo que recibas y usar curl o Bruno.

El registro siempre asigna `READER`. Para crear el primer administrador, registra y verifica una cuenta de uso administrativo y ejecuta esta consulta como operador autorizado de PostgreSQL. Sustituye el correo de ejemplo.

```sql
BEGIN;
WITH promoted AS (
    UPDATE users SET role = 'ADMIN', updated_at = now()
    WHERE lower(email) = 'administrador@example.com' AND enabled AND email_verified
    RETURNING id
)
UPDATE auth_sessions SET revoked_at = now()
WHERE user_id IN (SELECT id FROM promoted) AND revoked_at IS NULL;
COMMIT;
```

Vuelve a iniciar sesión para usar los endpoints administrativos.

## API REST

Base `/api/v1`. Los cuerpos son JSON salvo la respuesta de lectura, que es texto UTF-8. Las fechas usan ISO 8601, por ejemplo `2027-01-15T18:00:00Z`. Las listas admiten `page` desde 0 y `size` entre 1 y 100. Los errores de validación y del dominio se devuelven como `application/problem+json`.

### Cuenta y sesión

| Método y ruta | Solicitud |
| --- | --- |
| `GET /health` | Comprueba la conexión con PostgreSQL. |
| `POST /auth/register` | `name`, `email`, `password`. Responde 202 también para cuentas ya registradas. |
| `POST /auth/login` | `email`, `password`. Devuelve el access token y establece la cookie de refresh. |
| `GET /auth/csrf` | Devuelve el valor y el nombre del encabezado CSRF y establece su cookie. |
| `POST /auth/refresh` | Cookies de refresh y CSRF, más el encabezado CSRF. Rota el refresh token. |
| `POST /auth/logout` | Cookies y encabezado CSRF. Revoca la sesión. |
| `POST /auth/verify-email` | `token`. |
| `POST /auth/resend-verification` | `email`. |
| `POST /auth/forgot-password` | `email`. |
| `POST /auth/reset-password` | `token`, `password`. Revoca las sesiones de la cuenta. |

En las rutas protegidas, envía `Authorization: Bearer <accessToken>`. El JWT dura 10 minutos. La sesión de refresh dura hasta 30 días y usa una cookie HttpOnly con SameSite=Strict. La app web debe usar `credentials: "include"` para las rutas que crean o usan cookies, guardar el access token en memoria y evitar lanzar varias llamadas de refresh simultáneas. El servidor trata un refresh token reutilizado como señal para revocar esa sesión.

### Catálogo y préstamos

| Método y ruta | Solicitud |
| --- | --- |
| `GET /catalog/search` | `q`, `provider` (`open-library` o `gutendex`), `field` (`all`, `title`, `author` o `isbn`), `page` y `size`. Open Library admite filtros por campo. Gutendex busca título y autor en una misma consulta. |
| `GET /catalog/{provider}/{id}` | Open Library usa identificadores de obra, por ejemplo `OL66554W`. Gutendex usa un número. |
| `POST /loans` | `provider` (`GUTENDEX`), `externalId`. Crea una solicitud pendiente. |
| `GET /loans/me` | Historial personal y filtro opcional `status`. |
| `GET /loans/{id}` y `GET /loans/{id}/read` | Detalles o lectura de un préstamo propio. |
| `POST /loans/{id}/return` | Finaliza un préstamo activo o vencido. |
| `POST /loans/{id}/renew` | `reason`. |
| `POST /loans/{id}/change` | `provider`, `externalId`, `reason`. |
| `GET /loans/me/requests` | Solicitudes de renovación y cambio. |
| `POST /reservations` | `provider`, `externalId`. Guarda una reserva personal cuando los cinco espacios están ocupados. |
| `GET /reservations`, `DELETE /reservations/{id}` | Consulta y cancelación de reservas. Solicitar el préstamo cuando haya espacio completa la reserva. |

Open Library provee metadatos. La lectura completa usa texto de Project Gutenberg: Gutendex debe indicar `copyright=false`, el formato debe apuntar al texto del mismo libro en Gutenberg y el identificador debe estar autorizado para el despliegue. Configura `GUTENBERG_ALLOWED_IDS` con los identificadores revisados para la jurisdicción y el público del servicio, separados por comas. Para evaluar el flujo en un entorno de desarrollo puedes habilitar `GUTENBERG_ALLOW_US_PUBLIC_DOMAIN=true`, que usa la clasificación de dominio público estadounidense de Gutendex.

### Mensajería y administración

| Método y ruta | Solicitud |
| --- | --- |
| `POST /conversations` | `subject`, `content`. |
| `GET /conversations`, `GET /conversations/{id}` | Lista personal y detalle. |
| `GET /conversations/{id}/messages`, `POST /conversations/{id}/messages` | Lista y envío de mensajes con `content`. |
| `PATCH /conversations/{id}/read` | `throughMessageId`. |
| `GET /admin/users`, `PATCH /admin/users/{id}` | Consulta y habilitación de lectores mediante `enabled`. |
| `GET /admin/loans`, `POST /admin/loans` | Consulta y creación con `userId`, `provider`, `externalId`, `dueDate`, `startDate` opcional. |
| `PATCH /admin/loans/{id}`, `PATCH /admin/loans/{id}/approve` | `dueDate` y `startDate` opcional. |
| `PATCH /admin/loans/{id}/reject`, `PATCH /admin/loans/{id}/cancel` | Resuelve la solicitud pendiente o cancela el préstamo, según la acción. |
| `GET /admin/requests` | Lista renovaciones y cambios. |
| `PATCH /admin/requests/{id}/approve`, `PATCH /admin/requests/{id}/reject` | `adminResponse` y `dueDate` al aprobar. |
| `/admin/conversations` | Lista, detalle, mensajes y lectura con las mismas rutas de consulta y respuesta. `PATCH /admin/conversations/{id}` recibe `status`. |
| `GET /admin/statistics`, `GET /admin/audit` | Indicadores y registro de acciones administrativas. |

Ejemplo de registro.

```bash
curl -i http://localhost:8080/api/v1/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"name":"Ana","email":"ana@example.com","password":"contraseña-de-ejemplo"}'
```

## Cómo está organizado

- `auth` y `security` validan credenciales, administran sesiones revocables y obtienen el usuario y sus permisos de la autenticación. BCrypt protege las contraseñas y PostgreSQL conserva hashes de los tokens de un solo uso.
- `user` conserva la entidad JPA y el repositorio de cuenta. Los flujos que necesitan bloqueos, restricciones parciales, UPSERT o proyecciones específicas usan `JdbcClient` y transacciones de Spring.
- `catalog` consulta proveedores bajo demanda. `book` guarda referencias únicamente cuando una operación las necesita.
- `loan` y `request` bloquean la fila del lector al asignar un espacio. PostgreSQL reserva los espacios 1 a 5 con un índice único y protege la identidad de cada libro en préstamos pendientes, activos o vencidos. Los cambios reemplazan ambos préstamos en una transacción.
- `notification` encola correos en la misma transacción que genera el evento. El scheduler reclama trabajos con un plazo de procesamiento y envía a Resend con una clave estable de idempotencia. Los enlaces de cuenta se cifran en la cola y el contenido se elimina al terminar el envío.
- `message`, `reservation` y `audit` gestionan conversaciones, reservas y auditoría administrativa.

## Pruebas y despliegue

Con PostgreSQL temporal configurado mediante las tres variables de base, ejecuta `./mvnw clean verify`. Usa una base exclusiva de pruebas. Los tests de integración crean cuentas y préstamos, simulan las API de catálogo y Resend y comprueban sesiones, permisos, concurrencia, vencimiento, renovaciones, cambios y deduplicación de avisos.

Para construir y ejecutar el contenedor de producción de forma local, usa `docker build -t superlibrary .` y configura las variables de entorno apuntando a un PostgreSQL accesible desde el contenedor.

En Render, crea el servicio Docker desde `render.yaml`, carga los secretos y configura el dominio `api.superlibrary.online`. Copia el registro DNS que Render indique en Namecheap. Configura el frontend en `https://superlibrary.online` para que las cookies sean del mismo sitio. Los jobs de Spring se ejecutan mientras la instancia está activa. El endpoint de lectura valida las fechas en cada solicitud, con independencia del scheduler.

## Portal de lectores y administración

El registro requiere una dirección de Gmail. SuperLibrary comprueba el acceso al buzón mediante el enlace de verificación. Las cuentas sin verificar no pueden consultar el catálogo ni pedir préstamos. Las cuentas existentes conservan su correo.

| Método y ruta | Uso |
| --- | --- |
| `GET /api/v1/me` | Identidad, rol y campo `verified` del usuario de la sesión |
| `GET /api/v1/catalog/search?provider=gutendex&q=` | Explorar el catálogo. Con una lista de hasta 100 identificadores autorizados, la consulta se limita a ellos cuando el permiso general está desactivado |
| `POST /api/v1/loans` | Para iniciar hoy, enviar `provider`, `externalId` y `dueDate` en ISO 8601 con zona. Omitir la fecha conserva el flujo de aprobación anterior |
| `POST /api/v1/admin/users/{id}/bonus` | Crea una conversación con el lector verificado. Recibe `content` y el booleano `email` para añadir una copia a la cola de Resend |
| `PATCH /api/v1/admin/loans/{id}/cancel` | Retira el acceso al préstamo y libera el cupo de forma definitiva |

Las confirmaciones y recordatorios dependen del proceso de tareas programadas y la clave de Resend. Un proceso suspendido no puede garantizar entrega exactamente 24 horas antes del vencimiento. El servidor comprueba el acceso al solicitar cada texto.

## Diagnóstico de verificación

En desarrollo usa `FRONTEND_URL=http://localhost:4200` y arranca el perfil dev. Configura `RESEND_API_KEY` y `RESEND_FROM` solo en Spring Boot. Reinicia al cambiar las variables. El trabajo programado recoge mensajes cada 30 segundos. Repetir el registro conserva la contraseña y puede reemitir el enlace de una cuenta pendiente después de un minuto.

Consulta los últimos intentos en la base del backend sustituyendo el correo de ejemplo. Evita compartir claves, enlaces o cuerpos de mensajes.

```sql
SELECT u.enabled, u.email_verified, n.type, n.status, n.retry_count, n.created_at, n.sent_at
FROM users u LEFT JOIN notifications n ON n.user_id=u.id AND n.type IN ('VERIFY','RESET')
WHERE lower(u.email)=lower('cuenta@example.com')
ORDER BY n.created_at DESC LIMIT 6;
```

PENDING indica espera o reintento. FAILED puede indicar rechazo, vencimiento o sustitución del enlace. Consulta los logs de Spring y el panel de Resend. SENT indica aceptación del proveedor. Revisa la entrega en Resend y el spam de Gmail.
