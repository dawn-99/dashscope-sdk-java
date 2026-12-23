// Copyright (c) Alibaba, Inc. and its affiliates.
package com.alibaba.dashscope.applications.agentstudio.sandbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.alibaba.dashscope.applications.agentstudio.sandbox.internal.PlatformHttp;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Spawns the shipped preview.mjs against a local application stub. The media branch
 * forwards a platform-started application: the health probe must carry the traffic token, the
 * application keeps its own cookies and bearer token, pages may send an origin referrer, page
 * navigation revalidates, and downloads keep their filenames. The Hermes branch signs in with the
 * application's password form and keeps that session to itself. The OpenClaw branch keeps its
 * stricter rules: only the Gateway Token and avatar credentials reach the upstream.
 */
class SandboxWebUiMediaProxyTest {
  private static final File DISCARD = new File(File.separatorChar == '\\' ? "NUL" : "/dev/null");
  private static final String[] FORWARDED =
      new String[] {"authorization", "cookie", "referer", "if-none-match", "if-modified-since",
          "host", "e2b-traffic-access-token", "origin"};

  @TempDir Path temporary;
  private final List<RecordedRequest> seen = new ArrayList<>();
  private MockWebServer upstream;
  private Process proxy;
  private Path script;
  private String base;
  private String entry;

  @BeforeEach
  void setUp() throws Exception {
    assumeTrue(nodeAvailable());
    upstream = new MockWebServer();
    upstream.setDispatcher(new ApplicationStub());
    upstream.start(InetAddress.getByName("127.0.0.1"), 0);
    script = temporary.resolve("preview.mjs");
    try (InputStream source =
        SandboxWebUiMediaProxyTest.class.getResourceAsStream("/sandbox/web-preview/preview.mjs")) {
      assertNotNull(source);
      Files.copy(source, script, StandardCopyOption.REPLACE_EXISTING);
    }
    startProxy(true);
  }

  /** Starts the proxy again in media or OpenClaw mode; the OpenClaw mode signs in with its Gateway Token. */
  private void startProxy(boolean media) throws Exception {
    ObjectNode settings =
        PlatformHttp.JSON
            .createObjectNode()
            .put("upstream", "http://127.0.0.1:" + upstream.getPort() + "/")
            .put("loginToken", media ? "" : "gateway-1")
            .put("openClaw", !media)
            .put("autoPairOpenClaw", false)
            .put("media", media)
            .put("healthPath", "/system_stats");
    settings.putObject("sandboxHeaders").put("e2b-traffic-access-token", "traffic-1");
    assertNotNull(startProxy(settings), "the proxy must print its loopback entry");
  }

  /** Hermes mode: the proxy signs in with the password form the SDK read from the instance. */
  private String startHermesProxy(String password) throws Exception {
    ObjectNode settings =
        PlatformHttp.JSON
            .createObjectNode()
            .put("upstream", "http://127.0.0.1:" + upstream.getPort() + "/")
            .put("loginToken", "")
            .put("openClaw", false)
            .put("autoPairOpenClaw", false)
            .put("media", false)
            .put("healthPath", "");
    settings.putObject("sandboxHeaders").put("e2b-traffic-access-token", "traffic-1");
    settings
        .putObject("passwordLogin")
        .put("provider", "basic")
        .put("username", "bailian")
        .put("password", password);
    return startProxy(settings);
  }

  /** Returns the loopback entry, or null when the proxy refused to serve. */
  private String startProxy(ObjectNode settings) throws Exception {
    stopProxy();
    proxy =
        new ProcessBuilder("node", "--use-system-ca", script.toString())
            .redirectError(ProcessBuilder.Redirect.to(DISCARD))
            .start();
    OutputStream input = proxy.getOutputStream();
    input.write(PlatformHttp.JSON.writeValueAsBytes(settings));
    input.write('\n');
    input.flush();
    input.close();
    BufferedReader output =
        new BufferedReader(new InputStreamReader(proxy.getInputStream(), StandardCharsets.UTF_8));
    FutureTask<String> ready = new FutureTask<>(output::readLine);
    Thread reader = new Thread(ready, "sandbox-preview-ready");
    reader.setDaemon(true);
    reader.start();
    String address = ready.get(20, TimeUnit.SECONDS);
    output.close();
    if (address != null) {
      assertTrue(address.matches("http://127\\.0\\.0\\.1:[0-9]+/__preview/[A-Za-z0-9_-]+"), address);
      base = address.substring(0, address.indexOf("/__preview/"));
      entry = address.substring(base.length());
    }
    return address;
  }

  @AfterEach
  void tearDown() throws Exception {
    stopProxy();
    if (upstream != null) {
      upstream.shutdown();
    }
    if (script != null) {
      Files.deleteIfExists(script);
    }
  }

  private void stopProxy() throws InterruptedException {
    if (proxy != null) {
      proxy.destroyForcibly();
      proxy.waitFor(5, TimeUnit.SECONDS);
      proxy = null;
    }
  }

  @Test
  void healthProbeCarriesTheTrafficTokenAndTheEntryIsOneTime() throws Exception {
    RecordedRequest probe = lastUpstream("/system_stats");
    assertEquals("traffic-1", probe.getHeader("e2b-traffic-access-token"));
    assertNull(probe.getHeader("Cookie"));
    String session = enter();
    assertTrue(session.startsWith("sandbox_preview_"));
    // The entry is consumed and later requests need the session cookie.
    assertEquals(403, status(base + entry));
    assertEquals(403, status(base + "/"));
    assertNull(findUpstream("/"));
  }

  @Test
  void applicationCookiesPassThroughWhileThePreviewCookieStaysLocal() throws Exception {
    String session = enter();
    HttpURLConnection page = open(base + "/", "GET");
    page.setRequestProperty("Cookie", session + "; app_session=abc");
    page.setRequestProperty("Referer", base + "/some/page?x=1");
    page.setRequestProperty("Sec-Fetch-Dest", "document");
    assertEquals(200, page.getResponseCode());
    assertTrue(page.getContentType().startsWith("text/html"));
    // FC's bare attachment header on pages is dropped; the application's cookie is kept.
    assertNull(page.getHeaderField("Content-Disposition"));
    assertTrue(page.getHeaderField("Set-Cookie").startsWith("app_session=abc"));
    // Toonflow checks Referer on same-origin GETs; `origin` still hides the one-time entry path.
    assertEquals("origin", page.getHeaderField("Referrer-Policy"));
    assertEquals("no-store", page.getHeaderField("Cache-Control"));
    assertEquals("<html>ok</html>", body(page));
    RecordedRequest request = lastUpstream("/");
    assertEquals("app_session=abc", request.getHeader("Cookie"));
    assertEquals("http://127.0.0.1:" + upstream.getPort() + "/some/page?x=1", request.getHeader("Referer"));
    assertEquals("127.0.0.1:" + upstream.getPort(), request.getHeader("Host"));
    assertEquals("traffic-1", request.getHeader("e2b-traffic-access-token"));
  }

  @Test
  void navigationRevalidatesWhileApiCallsKeepConditionalHeaders() throws Exception {
    String session = enter();
    HttpURLConnection navigation = open(base + "/echo", "GET");
    navigation.setRequestProperty("Cookie", session);
    navigation.setRequestProperty("Sec-Fetch-Dest", "document");
    navigation.setRequestProperty("If-None-Match", "\"v1\"");
    navigation.setRequestProperty("If-Modified-Since", "Yesterday");
    JsonNode echoed = PlatformHttp.JSON.readTree(body(navigation));
    assertTrue(echoed.path("if-none-match").isNull());
    assertTrue(echoed.path("if-modified-since").isNull());
    HttpURLConnection api = open(base + "/echo", "GET");
    api.setRequestProperty("Cookie", session);
    api.setRequestProperty("Sec-Fetch-Dest", "empty");
    api.setRequestProperty("Accept", "application/json");
    api.setRequestProperty("If-None-Match", "\"v1\"");
    assertEquals("\"v1\"", PlatformHttp.JSON.readTree(body(api)).path("if-none-match").asText());

    HttpURLConnection notModified = open(base + "/page", "GET");
    notModified.setRequestProperty("Cookie", session);
    notModified.setRequestProperty("Sec-Fetch-Dest", "document");
    notModified.setRequestProperty("If-None-Match", "\"stale\"");
    assertEquals(304, notModified.getResponseCode());
    // A 304 must not adopt FC's generic type or download header.
    assertNull(notModified.getContentType());
    assertNull(notModified.getHeaderField("Content-Disposition"));
    assertEquals("\"v1\"", notModified.getHeaderField("ETag"));
    assertNull(lastUpstream("/page").getHeader("If-None-Match"));
  }

  @Test
  void downloadsKeepTheirFilenameAndForeignOriginsAreRejected() throws Exception {
    String session = enter();
    HttpURLConnection download = open(base + "/download", "GET");
    download.setRequestProperty("Cookie", session);
    assertEquals(200, download.getResponseCode());
    assertEquals("attachment; filename=\"a.bin\"", download.getHeaderField("Content-Disposition"));
    assertEquals("bin", body(download));
    // HttpURLConnection silently drops Host and Origin; a raw request proves the proxy rejects
    // requests that were not issued by the preview page itself.
    int port = Integer.parseInt(base.substring(base.lastIndexOf(':') + 1));
    String request =
        "GET / HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nCookie: " + session + "\r\n";
    assertEquals(403, rawStatus(port, request + "Origin: https://evil.example\r\n"));
    assertEquals(403, rawStatus(port, request + "Sec-Fetch-Site: cross-site\r\n"));
    assertEquals(403, rawStatus(port, request.replaceFirst("127.0.0.1", "evil.example")));
    assertNull(findUpstream("/"));
  }

  @Test
  void applicationBearerTokensPassThrough() throws Exception {
    String session = enter();
    HttpURLConnection api = open(base + "/echo", "GET");
    api.setRequestProperty("Cookie", session);
    api.setRequestProperty("Sec-Fetch-Dest", "empty");
    api.setRequestProperty("Accept", "application/json");
    api.setRequestProperty("Authorization", "Bearer app-session");
    // ArcReel sends its own login token on every API call; the proxy holds no credential for it.
    assertEquals("Bearer app-session",
        PlatformHttp.JSON.readTree(body(api)).path("authorization").asText());
  }

  @Test
  void openClawForwardsOnlyTheGatewayTokenAndSendsNoReferrer() throws Exception {
    startProxy(false);
    HttpURLConnection connect = open(base + entry, "GET");
    assertEquals(303, connect.getResponseCode());
    assertEquals("/#token=gateway-1", connect.getHeaderField("Location"));
    String session = connect.getHeaderField("Set-Cookie").split(";", 2)[0];
    HttpURLConnection gateway = open(base + "/echo", "GET");
    gateway.setRequestProperty("Cookie", session);
    gateway.setRequestProperty("Authorization", "Bearer gateway-1");
    gateway.setRequestProperty("Referer", base + "/chat");
    assertEquals("Bearer gateway-1",
        PlatformHttp.JSON.readTree(body(gateway)).path("authorization").asText());
    assertNull(lastUpstream("/echo").getHeader("Referer"));

    HttpURLConnection avatar = open(base + "/avatar/1", "GET");
    avatar.setRequestProperty("Cookie", session);
    avatar.setRequestProperty("Authorization", "Bearer abc.def");
    assertEquals(404, avatar.getResponseCode());
    assertEquals("Bearer abc.def", lastUpstream("/avatar/1").getHeader("Authorization"));

    HttpURLConnection other = open(base + "/echo", "GET");
    other.setRequestProperty("Cookie", session);
    other.setRequestProperty("Authorization", "Bearer browser-session");
    assertTrue(PlatformHttp.JSON.readTree(body(other)).path("authorization").isNull());

    HttpURLConnection page = open(base + "/", "GET");
    page.setRequestProperty("Cookie", session);
    page.setRequestProperty("Sec-Fetch-Dest", "document");
    page.setRequestProperty("Authorization", "Bearer browser-session");
    assertEquals(200, page.getResponseCode());
    assertNull(lastUpstream("/").getHeader("Authorization"));
    assertNull(page.getHeaderField("Set-Cookie"));
    assertEquals("no-referrer", page.getHeaderField("Referrer-Policy"));
  }

  @Test
  void hermesProxySignsInOnceAndKeepsTheApplicationSession() throws Exception {
    assertNotNull(startHermesProxy("unit-password-0123456789"), "the proxy must sign in first");
    RecordedRequest login = lastUpstream("/auth/password-login");
    assertEquals("POST", login.getMethod());
    assertEquals("traffic-1", login.getHeader("e2b-traffic-access-token"));
    assertEquals("application/json", login.getHeader("Content-Type"));
    JsonNode form = PlatformHttp.JSON.readTree(login.getBody().readUtf8());
    assertEquals("basic", form.path("provider").asText());
    assertEquals("bailian", form.path("username").asText());
    assertEquals("unit-password-0123456789", form.path("password").asText());
    String session = enter();
    HttpURLConnection page = open(base + "/", "GET");
    page.setRequestProperty("Cookie", session);
    page.setRequestProperty("Sec-Fetch-Dest", "document");
    assertEquals(200, page.getResponseCode());
    // The application's session never reaches the browser, nor does the browser's cookie reach
    // the application: only the proxy's signed-in session travels upstream.
    assertNull(page.getHeaderField("Set-Cookie"));
    HttpURLConnection api = open(base + "/echo", "GET");
    api.setRequestProperty("Cookie", session + "; hermes_session=evil");
    api.setRequestProperty("Sec-Fetch-Dest", "empty");
    assertEquals(200, api.getResponseCode());
    assertEquals("hermes_session=xyz",
        PlatformHttp.JSON.readTree(body(api)).path("cookie").asText());
    assertEquals(1, countUpstream("/auth/password-login"));
  }

  @Test
  void hermesProxyRefusesToServeWhenTheSignInFails() throws Exception {
    assertNull(startHermesProxy("wrong-password"));
    RecordedRequest login = lastUpstream("/auth/password-login");
    assertEquals("POST", login.getMethod());
    // The proxy holds no session before the sign-in succeeds, so it sends no cookie.
    assertNull(login.getHeader("Cookie"));
    assertEquals(1, countUpstream("/auth/password-login"));
    assertNull(findUpstream("/"));
  }

  private String enter() throws IOException {
    HttpURLConnection connection = open(base + entry, "GET");
    assertEquals(303, connection.getResponseCode());
    assertEquals("/", connection.getHeaderField("Location"));
    String cookie = connection.getHeaderField("Set-Cookie");
    assertTrue(cookie.contains("HttpOnly") && cookie.contains("SameSite=Strict"));
    return cookie.split(";", 2)[0];
  }

  private static int status(String url) throws IOException {
    return open(url, "GET").getResponseCode();
  }

  private static int rawStatus(int port, String headers) throws IOException {
    try (Socket socket = new Socket("127.0.0.1", port)) {
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write((headers + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
      BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
      String statusLine = reader.readLine();
      assertNotNull(statusLine);
      return Integer.parseInt(statusLine.split(" ")[1]);
    }
  }

  private static HttpURLConnection open(String url, String method) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
    connection.setInstanceFollowRedirects(false);
    connection.setRequestMethod(method);
    connection.setConnectTimeout(5_000);
    connection.setReadTimeout(10_000);
    return connection;
  }

  private static String body(HttpURLConnection connection) throws IOException {
    InputStream stream =
        connection.getResponseCode() >= 400 ? connection.getErrorStream() : connection.getInputStream();
    if (stream == null) {
      return "";
    }
    try (Reader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
      StringBuilder text = new StringBuilder();
      char[] buffer = new char[4096];
      for (int count = reader.read(buffer); count >= 0; count = reader.read(buffer)) {
        text.append(buffer, 0, count);
      }
      return text.toString();
    }
  }

  private RecordedRequest findUpstream(String path) {
    synchronized (seen) {
      for (int index = seen.size() - 1; index >= 0; index--) {
        if (path.equals(seen.get(index).getRequestUrl().encodedPath())) {
          return seen.get(index);
        }
      }
    }
    return null;
  }

  private RecordedRequest lastUpstream(String path) {
    RecordedRequest request = findUpstream(path);
    assertNotNull(request, "no upstream request for " + path);
    return request;
  }

  private int countUpstream(String path) {
    synchronized (seen) {
      int count = 0;
      for (RecordedRequest request : seen) {
        if (path.equals(request.getRequestUrl().encodedPath())) {
          count++;
        }
      }
      return count;
    }
  }

  private static JsonNode loginForm(RecordedRequest request) {
    try {
      // Reading consumes the buffer; keep the body intact for the test's own assertions.
      return PlatformHttp.JSON.readTree(request.getBody().clone().readUtf8());
    } catch (IOException invalid) {
      return PlatformHttp.JSON.createObjectNode();
    }
  }

  private final class ApplicationStub extends Dispatcher {
    @Override
    public MockResponse dispatch(RecordedRequest request) {
      synchronized (seen) {
        seen.add(request);
      }
      String path = request.getRequestUrl().encodedPath();
      if ("/auth/password-login".equals(path)) {
        JsonNode form = loginForm(request);
        boolean signedIn =
            "POST".equals(request.getMethod())
                && "traffic-1".equals(request.getHeader("e2b-traffic-access-token"))
                && "basic".equals(form.path("provider").asText())
                && "bailian".equals(form.path("username").asText())
                && "unit-password-0123456789".equals(form.path("password").asText());
        return signedIn
            ? new MockResponse()
                .setResponseCode(200)
                .addHeader("Set-Cookie", "hermes_session=xyz; Path=/; HttpOnly")
                .setBody("{}")
            : new MockResponse().setResponseCode(401);
      }
      if ("/system_stats".equals(path)) {
        return "traffic-1".equals(request.getHeader("e2b-traffic-access-token"))
            ? new MockResponse().setResponseCode(200).setBody("{}")
            : new MockResponse().setResponseCode(403);
      }
      if ("/".equals(path)) {
        return new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/html; charset=utf-8")
            .addHeader("Set-Cookie", "app_session=abc; Path=/")
            .addHeader("Content-Disposition", "attachment")
            .setBody("<html>ok</html>");
      }
      if ("/page".equals(path)) {
        return new MockResponse()
            .setResponseCode(304)
            .addHeader("Content-Type", "application/octet-stream")
            .addHeader("Content-Disposition", "attachment")
            .addHeader("ETag", "\"v1\"");
      }
      if ("/download".equals(path)) {
        return new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/octet-stream")
            .addHeader("Content-Disposition", "attachment; filename=\"a.bin\"")
            .setBody("bin");
      }
      if ("/echo".equals(path)) {
        ObjectNode echo = PlatformHttp.JSON.createObjectNode();
        for (String name : FORWARDED) {
          echo.put(name, request.getHeader(name));
        }
        return new MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(echo.toString());
      }
      return new MockResponse().setResponseCode(404);
    }
  }

  private static boolean nodeAvailable() {
    Process node = null;
    try {
      node = new ProcessBuilder("node", "--use-system-ca", "--version").start();
      return node.waitFor(5, TimeUnit.SECONDS) && node.exitValue() == 0;
    } catch (IOException | InterruptedException unavailable) {
      return false;
    } finally {
      if (node != null && node.isAlive()) {
        node.destroyForcibly();
      }
    }
  }
}
