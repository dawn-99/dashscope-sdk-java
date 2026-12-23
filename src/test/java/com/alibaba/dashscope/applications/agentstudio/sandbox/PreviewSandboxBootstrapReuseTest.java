// Copyright (c) Alibaba, Inc. and its affiliates.
package com.alibaba.dashscope.applications.agentstudio.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.alibaba.dashscope.applications.agentstudio.sandbox.internal.PlatformHttp;
import com.alibaba.dashscope.applications.agentstudio.sandbox.template.OfficialImage;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The envd bootstrap must reuse one transport across its requests: a fresh transport per send
 * re-runs config resolution and tears down the connection pool every time. Wire-level proof: the
 * second request arrives on the same keep-alive connection (sequence number 1). Close must be
 * sticky: a late pairing-thread send after close is rejected, never served by a resurrected
 * transport that nobody would close.
 */
class PreviewSandboxBootstrapReuseTest {
  private MockWebServer server;

  @BeforeEach
  void setUp() throws IOException {
    server = new MockWebServer();
    // The bootstrap endpoint validator only accepts http on the literal 127.0.0.1 loopback.
    server.start(InetAddress.getByName("127.0.0.1"), 0);
  }

  @AfterEach
  void tearDown() throws IOException {
    server.shutdown();
  }

  private static byte[] frame(int flags, String json) {
    byte[] payload = json.getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(5 + payload.length)
        .put((byte) flags)
        .putInt(payload.length)
        .put(payload)
        .array();
  }

  private static MockResponse processStartResponse(String stdout) {
    String encoded = Base64.getEncoder().encodeToString(stdout.getBytes(StandardCharsets.UTF_8));
    Buffer body = new Buffer();
    body.write(frame(0, "{\"event\":{\"start\":{\"pid\":7}}}"));
    body.write(frame(0, "{\"event\":{\"data\":{\"stdout\":\"" + encoded + "\"}}}"));
    body.write(frame(0, "{\"event\":{\"end\":{\"exited\":true,\"exitCode\":0}}}"));
    body.write(frame(2, "{}"));
    return new MockResponse().setBody(body);
  }

  @Test
  void bootstrapReusesOneConnectionAcrossSends() throws Exception {
    server.enqueue(processStartResponse("DSH_WEB_TOKEN=tok123\n"));
    server.enqueue(new MockResponse());
    SandboxConnection connection =
        new SandboxConnection(
            // server.url() reverse-resolves to "localhost"; the validator wants literal 127.0.0.1.
            "example.com", "http://127.0.0.1:" + server.getPort() + "/", "envd-token", null, "1");
    PreviewSandboxBootstrap.Route route =
        PreviewSandboxBootstrap.prepare(
            "sbx-1", connection, OfficialImage.DEEPSEEK_HARNESS, false, "", "", "", "");
    try {
      assertEquals("tok123", route.loginToken());
      route.bootstrap().putFile("/tmp/probe", new byte[] {1});
      assertEquals(2, server.getRequestCount());
      RecordedRequest first = server.takeRequest();
      RecordedRequest second = server.takeRequest();
      assertEquals(0, first.getSequenceNumber());
      // Same TCP connection => one shared transport, not a fresh client per send.
      assertEquals(1, second.getSequenceNumber());
    } finally {
      route.bootstrap().close();
    }
  }

  @Test
  void sendAfterCloseIsRejectedWithoutResurrectingTransport() throws Exception {
    server.enqueue(processStartResponse("DSH_WEB_TOKEN=tok123\n"));
    // A non-sticky close would let a resurrected transport consume this response.
    server.enqueue(new MockResponse());
    SandboxConnection connection =
        new SandboxConnection(
            "example.com", "http://127.0.0.1:" + server.getPort() + "/", "envd-token", null, "1");
    PreviewSandboxBootstrap.Route route =
        PreviewSandboxBootstrap.prepare(
            "sbx-1", connection, OfficialImage.DEEPSEEK_HARNESS, false, "", "", "", "");
    PreviewSandboxBootstrap bootstrap = route.bootstrap();
    bootstrap.close();
    assertThrows(IOException.class, () -> bootstrap.putFile("/tmp/probe", new byte[] {1}));
    // Only the prepare request reached the wire; the closed bootstrap sent nothing.
    assertEquals(1, server.getRequestCount());
  }

  @Test
  void mediaRouteSkipsEnvdAndUsesThePortHostAndTrafficToken() throws Exception {
    for (OfficialImage image :
        new OfficialImage[] {OfficialImage.ARCREEL, OfficialImage.TOONFLOW, OfficialImage.COMFYUI}) {
      SandboxConnection connection =
          new SandboxConnection("example.com", null, null, "traffic-1", null);
      PreviewSandboxBootstrap.Route route =
          PreviewSandboxBootstrap.prepare("sbx-1", connection, image, true, "", "", "", "");
      // The platform already started the application: nothing reaches envd.
      assertEquals(0, server.getRequestCount());
      assertEquals(
          "https://" + image.webUiPort() + "-sbx-1.example.com/", route.upstream().toString());
      assertEquals("", route.loginToken());
      assertEquals(
          Collections.singletonMap("e2b-traffic-access-token", "traffic-1"), route.headers());
      assertTrue(route.media());
      assertEquals(image.healthPath(), route.healthPath());
      assertFalse(route.openClaw());
      assertNull(route.bootstrap());
      assertFalse(route.toString().contains("traffic-1"));
    }
    assertThrows(
        IOException.class,
        () ->
            PreviewSandboxBootstrap.prepare(
                "sbx-1",
                new SandboxConnection(null, null, "envd", "traffic-1", null),
                OfficialImage.COMFYUI,
                true,
                "",
                "",
                "",
                ""));
    assertThrows(
        IOException.class,
        () ->
            PreviewSandboxBootstrap.prepare(
                "sbx-1",
                new SandboxConnection("example.com", null, "envd", null, null),
                OfficialImage.COMFYUI,
                true,
                "",
                "",
                "",
                ""));
    assertEquals(0, server.getRequestCount());
  }

  private SandboxConnection hermesConnection() {
    // server.url() reverse-resolves to "localhost"; the validator wants literal 127.0.0.1.
    return new SandboxConnection(
        "example.com",
        "http://127.0.0.1:" + server.getPort() + "/",
        "envd-token",
        "traffic-1",
        null);
  }

  private static PreviewSandboxBootstrap.Route prepareHermes(SandboxConnection connection)
      throws IOException, InterruptedException {
    return PreviewSandboxBootstrap.prepare(
        "sbx-1", connection, OfficialImage.HERMES, true, "", "", "", "");
  }

  @Test
  void hermesRouteEnsuresTheDashboardAndSignsInWithTheInstancePassword() throws Exception {
    server.enqueue(processStartResponse("HERMES_WEB_READY\n"));
    server.enqueue(new MockResponse().setBody("unit-password-0123456789\n"));
    PreviewSandboxBootstrap.Route route = prepareHermes(hermesConnection());
    // Only the initializer and the password read reach envd.
    assertEquals(2, server.getRequestCount());
    RecordedRequest ensure = server.takeRequest();
    assertEquals("/process.Process/Start", ensure.getRequestUrl().encodedPath());
    // The Connect-RPC frame prefix is one flag byte and a four-byte length.
    Buffer processBody = ensure.getBody();
    processBody.skip(5);
    JsonNode process = PlatformHttp.JSON.readTree(processBody.readUtf8()).path("process");
    assertEquals("python3", process.path("cmd").asText());
    assertEquals(
        "/home/user/.bailian-hermes/initialize.py", process.path("args").get(0).asText());
    assertEquals("--web-ui", process.path("args").get(1).asText());
    RecordedRequest file = server.takeRequest();
    assertEquals("GET", file.getMethod());
    assertEquals("/files", file.getRequestUrl().encodedPath());
    assertEquals(
        "/home/user/.bailian-hermes/web-password", file.getRequestUrl().queryParameter("path"));
    assertEquals("user", file.getRequestUrl().queryParameter("username"));
    assertEquals("envd-token", file.getHeader("X-Access-Token"));
    assertEquals("traffic-1", file.getHeader("E2B-Traffic-Access-Token"));
    // Nothing else needs envd once the password has been read.
    assertNull(route.bootstrap());
    assertEquals("https://9119-sbx-1.example.com/", route.upstream().toString());
    assertEquals("", route.loginToken());
    assertEquals(
        Collections.singletonMap("e2b-traffic-access-token", "traffic-1"), route.headers());
    // The proxy signs in instead of probing a health path, which would select its media mode.
    assertFalse(route.media());
    assertEquals("", route.healthPath());
    assertFalse(route.openClaw());
    Map<String, String> login = new LinkedHashMap<>();
    login.put("provider", "basic");
    login.put("username", "bailian");
    login.put("password", "unit-password-0123456789");
    assertEquals(login, route.passwordLogin());
    assertFalse(route.toString().contains("unit-password-0123456789"));
  }

  @Test
  void hermesRouteRejectsUninitializedDashboardAndInvalidPassword() throws Exception {
    SandboxConnection connection = hermesConnection();
    server.enqueue(processStartResponse("BAILIAN_HERMES_READY\n"));
    IOException uninitialized =
        assertThrows(IOException.class, () -> prepareHermes(connection));
    assertEquals(
        "Hermes Web UI is not initialized; recreate the Sandbox", uninitialized.getMessage());
    server.enqueue(processStartResponse("HERMES_WEB_READY\n"));
    server.enqueue(new MockResponse().setBody("short\n"));
    assertEquals(
        "Invalid Hermes Web UI credential",
        assertThrows(IOException.class, () -> prepareHermes(connection)).getMessage());
    server.enqueue(processStartResponse("HERMES_WEB_READY\n"));
    server.enqueue(new MockResponse().setBody("has spaces and is long enough\n"));
    assertThrows(IOException.class, () -> prepareHermes(connection));
    // No password file is read after an initializer failure: one request for the first attempt,
    // two for each of the others.
    assertEquals(5, server.getRequestCount());
  }

  @Test
  void hermesRouteRequiresTheConnectionAndTrafficTokenBeforeEnvd() {
    String envd = "http://127.0.0.1:" + server.getPort() + "/";
    assertThrows(
        IOException.class,
        () ->
            prepareHermes(new SandboxConnection(null, envd, "envd-token", "traffic-1", null)));
    assertThrows(
        IOException.class,
        () ->
            prepareHermes(new SandboxConnection("example.com", null, null, "traffic-1", null)));
    IOException tokenless =
        assertThrows(
            IOException.class,
            () ->
                prepareHermes(
                    new SandboxConnection("example.com", envd, "envd-token", null, null)));
    assertEquals("Protected Sandbox returned no traffic access token", tokenless.getMessage());
    assertEquals(0, server.getRequestCount());
  }
}
