package agendo.asset;

import agendo.support.PhaseHttp;
import agendo.support.PhaseTestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AssetStorageTest {
    private static final String PASSWORD = "phase04-test-local-only";
    private static final byte[] FILE = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jvVsAAAAASUVORK5CYII=");

    @TempDir
    Path files;

    @Test
    void expiredTemporaryFileIsReclaimed() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(phasefixtures.AssetStorageFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + PASSWORD,
                "--agendo.asset.stage-cleanup-delay=PT0.2S", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var id = UUID.fromString(upload("http://127.0.0.1:" + port + "/api/v1", login(http)));
            var store = app.getBean(phasefixtures.AssetStorageFixture.ControllableStore.class);
            try (var content = store.open(id)) {
                assertArrayEquals(FILE, content.readAllBytes());
            }
            var clock = app.getBean(agendo.support.PhaseClock.class);
            clock.set(clock.instant().plus(java.time.Duration.ofHours(24)));
            boolean removed = false;
            var deadline = System.nanoTime() + java.time.Duration.ofSeconds(5).toNanos();
            while (!removed && System.nanoTime() < deadline) {
                try (var ignored = store.open(id)) {
                } catch (java.nio.file.NoSuchFileException missing) {
                    removed = true;
                }
                if (!removed) Thread.sleep(100);
            }
            assertTrue(removed, "过期的暂存文件应从文件存储中清理");
        }
    }

    @Test
    void storeFailureDoesNotPublishAsset() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(phasefixtures.AssetStorageFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + PASSWORD,
                "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var session = login(http);
            var uploadId = upload("http://127.0.0.1:" + port + "/api/v1", session);
            var store = app.getBean(phasefixtures.AssetStorageFixture.ControllableStore.class);
            store.rejectNextWrite = true;
            assertEquals(503, save(http, session, uploadId, UUID.randomUUID(), true).status());
            store.rejectNextVerification = true;
            assertEquals(503, save(http, session, uploadId, UUID.randomUUID(), true).status());
            assertEquals(0, http.as("a").json("GET", "/assets", null).body().path("items").size());
            assertEquals(0, http.as("a").json("GET", "/library", null).body().path("items").size());
            var saved = save(http, session, uploadId, UUID.randomUUID(), true);
            assertEquals(201, saved.status());
            assertEquals(200, http.as("b").json("POST", "/session", Map.of(
                    "username", "phase01_b", "password", PASSWORD)).status());
            assertEquals(404, http.as("b").json("GET", "/assets/" + saved.text("/id") + "/content", null).status());
        }
    }

    @Test
    void stageIsLimitedToFiveAndExpiresAfterOneDay() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().startWith(phasefixtures.AssetStorageFixture.class,
                "--spring.profiles.active=local", "--agendo.demo.password=" + PASSWORD,
                "--agendo.session.ttl=PT48H", "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            String api = "http://127.0.0.1:" + port + "/api/v1";
            var session = login(http);
            String first = upload(api, session);
            for (int i = 1; i < 5; i++) upload(api, session);
            assertEquals(413, uploadFile(api, session, "extra.png", "image/png", FILE).statusCode());
            var clock = app.getBean(agendo.support.PhaseClock.class);
            clock.set(clock.instant().plus(java.time.Duration.ofHours(24)));
            var expired = save(http, session, first, UUID.randomUUID(), true);
            assertEquals(409, expired.status());
            assertEquals("UPLOAD_EXPIRED", expired.text("/code"));
            upload(api, session);
        }
    }

    @Test
    void stagedReaderRequiresTheOriginalInteraction() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var session = login(http);
            var actor = app.getBean(agendo.user.service.UserSessionService.class)
                    .fromCookie(session.cookie().substring("JSESSIONID=".length())).orElseThrow().session().actor();
            var interaction = UUID.randomUUID();
            var upload = uploadFile("http://127.0.0.1:" + port + "/api/v1", session,
                    "meeting.png", "image/png", FILE, interaction);
            assertEquals(201, upload.statusCode(), upload.body());
            var id = UUID.fromString(tools.jackson.databind.json.JsonMapper.builder().build()
                    .readTree(upload.body()).path("id").asString());
            var reader = app.getBeanProvider(agendo.common.contract.PhasePorts.StagedAssetReader.class)
                    .getIfAvailable();
            assertNotNull(reader, "暂存文件读取接口应已注册");
            assertThrows(java.util.NoSuchElementException.class,
                    () -> reader.open(actor, UUID.randomUUID(), id));
            var input = reader.open(actor, interaction, id);
            assertEquals("image/png", input.mediaType());
            try (var stream = input.content()) {
                assertArrayEquals(FILE, stream.readAllBytes());
            }
        }
    }

    @Test
    void multipartAcceptsFilesUpToTheDocumentedLimit() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            String api = "http://127.0.0.1:" + port + "/api/v1";
            var session = login(http);
            var image = new java.awt.image.BufferedImage(700, 700, java.awt.image.BufferedImage.TYPE_INT_RGB);
            var random = new java.util.Random(42);
            int[] pixels = random.ints(700 * 700).toArray();
            image.setRGB(0, 0, 700, 700, pixels, 0, 700);
            var png = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "png", png);
            assertTrue(png.size() > 1024 * 1024);
            var accepted = uploadFile(api, session, "large.png", "image/png", png.toByteArray());
            assertEquals(201, accepted.statusCode(), accepted.body());
            var rejected = uploadFile(api, session, "too-large.png", "image/png", new byte[10 * 1024 * 1024 + 1]);
            assertEquals(413, rejected.statusCode(), rejected.body());
            assertTrue(rejected.body().contains("INPUT_TOO_LARGE"), rejected.body());
        }
    }

    @Test
    void acceptsMoreThanFiveTemporaryAttachmentsWithinTheByteLimit() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var session = login(new PhaseHttp(app));
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            String api = "http://127.0.0.1:" + port + "/api/v1";
            for (int i = 0; i < 6; i++) {
                var uploaded = uploadFile(api, session, "test.png", "image/png", FILE);
                assertEquals(201, uploaded.statusCode(), uploaded.body());
            }
        }
    }

    @Test
    void onlyTheUploaderCanReleaseTemporaryFiles() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var owner = login(http);
            var uploadId = upload("http://127.0.0.1:" + port + "/api/v1", owner);
            var outsider = http.as("b").json("POST", "/session",
                    Map.of("username", "phase01_b", "password", PASSWORD));
            assertEquals(200, outsider.status());
            assertEquals(404, http.as("b").json("DELETE", "/uploads/" + uploadId, null).status());
            assertEquals(404, save(http, outsider, uploadId, UUID.randomUUID(), true).status());
            assertEquals(204, http.as("a").json("DELETE", "/uploads/" + uploadId, null).status());
            assertEquals(409, save(http, owner, uploadId, UUID.randomUUID(), true).status());
        }
    }

    @Test
    void uploadsWordDocumentUsingItsDetectedType() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var result = uploadFile("http://127.0.0.1:" + port + "/api/v1", login(http),
                    "meeting.docx", "application/octet-stream", oneParagraphDocx());
            assertEquals(201, result.statusCode(), result.body());
            assertEquals("application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    tools.jackson.databind.json.JsonMapper.builder().build().readTree(result.body())
                            .path("mediaType").asString());
        }
    }

    private static byte[] oneParagraphDocx() throws Exception {
        var entries = Map.of(
                "[Content_Types].xml", """
                        <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                        <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                        <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                        </Types>
                        """,
                "_rels/.rels", """
                        <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                        <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                        </Relationships>
                        """,
                "word/document.xml", """
                        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                        <w:body><w:p><w:r><w:t>Meeting notes</w:t></w:r></w:p></w:body>
                        </w:document>
                        """);
        var output = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(output)) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return output.toByteArray();
    }

    @Test
    void uploadsPdfUsingItsDetectedType() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var result = uploadFile("http://127.0.0.1:" + port + "/api/v1", login(http),
                    "meeting.pdf", "application/octet-stream", onePagePdf());
            assertEquals(201, result.statusCode(), result.body());
            assertEquals("application/pdf", tools.jackson.databind.json.JsonMapper.builder().build()
                    .readTree(result.body()).path("mediaType").asString());
        }
    }

    private static byte[] onePagePdf() {
        var objects = java.util.List.of("<< /Type /Catalog /Pages 2 0 R >>",
                "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] >>");
        var file = new StringBuilder("%PDF-1.4\n");
        var xref = new StringBuilder("xref\n0 4\n0000000000 65535 f \n");
        for (int index = 0; index < objects.size(); index++) {
            xref.append(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", file.length()));
            file.append(index + 1).append(" 0 obj\n").append(objects.get(index)).append("\nendobj\n");
        }
        int start = file.length();
        return file.append(xref).append("trailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n")
                .append(start).append("\n%%EOF\n").toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    @Test
    void updatedMetadataIsSearchable() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            var session = login(http);
            var uploadId = upload("http://127.0.0.1:" + port + "/api/v1", session);
            var saved = save(http, session, uploadId, UUID.randomUUID(), true);
            assertEquals(201, saved.status());
            String id = saved.text("/id");
            var edited = http.as("a").json("PATCH", "/assets/" + id, Map.of(
                    "revision", saved.text("/revision"), "displayName", "Quarterly",
                    "purpose", "Planning", "keywords", java.util.List.of("Review")));
            assertEquals(200, edited.status(), edited.body().toString());
            for (String term : java.util.List.of("Quarterly", "Planning", "Review")) {
                var hit = http.as("a").json("GET", "/library?q=" + term, null);
                assertEquals(id, hit.text("/items/0/id"), term);
            }
            assertEquals(0, http.as("a").json("GET", "/library?q=absent", null).body().path("items").size());
        }
    }

    @Test
    void libraryRejectsInvalidPageSize() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            login(http);
            var missing = http.as("a").json("GET", "/library?limit=0", null);
            assertEquals(400, missing.status(), missing.body().toString());
        }
    }

    @Test
    void uploadAndSaveAreDistinct() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            String api = "http://127.0.0.1:" + port + "/api/v1";
            var client = HttpClient.newHttpClient();
            var session = login(http);
            var uploadId = upload(api, session);
            var library = http.as("a").json("GET", "/library", null);
            assertEquals(200, library.status());
            assertTrue(library.body().path("items").isArray());
            assertEquals(0, library.body().path("items").size());

            var saved = save(http, session, uploadId, UUID.randomUUID(), true);
            assertEquals(201, saved.status(), saved.body().toString());
            assertFalse(saved.body().has("objectKey"));
            assertEquals(saved.text("/id"), http.as("a").json("GET", "/library", null).text("/items/0/id"));
            assertEquals(204, http.as("a").json("DELETE", "/session", null).status());
            var relogin = login(http);
            var download = client.send(HttpRequest.newBuilder(URI.create(api + "/assets/" + saved.text("/id")
                            + "/content?download=true")).header("Cookie", relogin.cookie()).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, download.statusCode());
            assertArrayEquals(FILE, download.body());
        }
    }

    @Test
    void sameKeyReplaysAndNewIntentCreatesDistinctId() throws Exception {
        try (var app = PhaseTestContext.emptyMySql().start("--spring.profiles.active=local",
                "--agendo.demo.password=" + PASSWORD, "--agendo.files.root=" + files)) {
            var http = new PhaseHttp(app);
            int port = ((WebServerApplicationContext) app).getWebServer().getPort();
            String api = "http://127.0.0.1:" + port + "/api/v1";
            var session = login(http);
            var id = upload(api, session);
            var key = UUID.randomUUID();
            var saved = save(http, session, id, key, true);
            assertEquals(201, saved.status(), saved.body().toString());
            var replay = save(http, session, id, key, true);
            assertEquals(200, replay.status(), replay.body().toString());
            assertEquals(saved.text("/id"), replay.text("/id"));
            var changed = save(http, session, id, key, false);
            assertEquals(409, changed.status(), changed.body().toString());
            assertEquals("IDEMPOTENCY_CONFLICT", changed.text("/code"));
            var second = save(http, session, upload(api, session), UUID.randomUUID(), true);
            assertEquals(201, second.status(), second.body().toString());
            assertNotEquals(saved.text("/id"), second.text("/id"));
        }
    }

    private static String upload(String api, PhaseHttp.Reply session) throws Exception {
        var response = uploadFile(api, session, "meeting.png", "image/png", FILE);
        assertEquals(201, response.statusCode(), response.body());
        return tools.jackson.databind.json.JsonMapper.builder().build().readTree(response.body()).path("id").asString();
    }

    private static HttpResponse<String> uploadFile(String api, PhaseHttp.Reply session, String name,
                                                   String type, byte[] bytes) throws Exception {
        return uploadFile(api, session, name, type, bytes, null);
    }

    private static HttpResponse<String> uploadFile(String api, PhaseHttp.Reply session, String name,
                                                   String type, byte[] bytes, UUID interaction) throws Exception {
        var boundary = "phase04-test-boundary";
        var interactionPart = interaction == null ? "" : "--" + boundary
                + "\r\nContent-Disposition: form-data; name=\"interactionId\"\r\n\r\n" + interaction + "\r\n";
        var body = HttpRequest.BodyPublishers.concat(
                HttpRequest.BodyPublishers.ofString(interactionPart + "--" + boundary + "\r\n"
                        + "Content-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\n"
                        + "Content-Type: " + type + "\r\n\r\n"),
                HttpRequest.BodyPublishers.ofByteArray(bytes),
                HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
        var request = HttpRequest.newBuilder(URI.create(api + "/uploads"))
                .header("Cookie", session.cookie()).header("Origin", PhaseHttp.ORIGIN)
                .header("X-CSRF-Token", session.text("/csrfToken"))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary).POST(body).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static PhaseHttp.Reply save(PhaseHttp http, PhaseHttp.Reply session, String uploadId, UUID key,
                                        boolean inLibrary) throws Exception {
        return http.raw("POST", "/assets", Map.of("Cookie", session.cookie(), "Origin", PhaseHttp.ORIGIN,
                "X-CSRF-Token", session.text("/csrfToken"), "Idempotency-Key", key.toString()),
                Map.of("uploadId", uploadId, "inLibrary", inLibrary));
    }

    private static PhaseHttp.Reply login(PhaseHttp http) throws Exception {
        var session = http.as("a").json("POST", "/session",
                Map.of("username", "phase01_a", "password", PASSWORD));
        assertEquals(200, session.status(), session.body().toString());
        return session;
    }
}
