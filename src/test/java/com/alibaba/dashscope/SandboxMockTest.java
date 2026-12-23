// Copyright (c) Alibaba, Inc. and its affiliates.
package com.alibaba.dashscope;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.alibaba.dashscope.applications.agentstudio.sandbox.BailianSandboxClient;
import com.alibaba.dashscope.applications.agentstudio.sandbox.SandboxApiException;
import com.alibaba.dashscope.applications.agentstudio.sandbox.SandboxCreateRequest;
import com.alibaba.dashscope.applications.agentstudio.sandbox.SandboxHandle;
import com.alibaba.dashscope.applications.agentstudio.sandbox.SandboxWebUi;
import com.alibaba.dashscope.applications.agentstudio.sandbox.SandboxesClient;
import com.alibaba.dashscope.applications.agentstudio.sandbox.agent.EventSubscription;
import com.alibaba.dashscope.applications.agentstudio.sandbox.agent.LaunchRequest;
import com.alibaba.dashscope.applications.agentstudio.sandbox.agent.ModelConfig;
import com.alibaba.dashscope.applications.agentstudio.sandbox.agent.OperationHandle;
import com.alibaba.dashscope.applications.agentstudio.sandbox.agent.TurnHandle;
import com.alibaba.dashscope.applications.agentstudio.sandbox.agent.TurnResult;
import com.alibaba.dashscope.applications.agentstudio.sandbox.template.OfficialImage;
import com.alibaba.dashscope.applications.agentstudio.sandbox.template.TemplateCreateRequest;
import com.alibaba.dashscope.applications.agentstudio.sandbox.template.TemplateFile;
import com.alibaba.dashscope.applications.agentstudio.sandbox.template.TemplateInfo;
import com.alibaba.dashscope.applications.agentstudio.sandbox.template.TemplateUpdateRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Public Sandbox APIs exercised over HTTP; no real Sandbox or model is required. */
class SandboxMockTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SANDBOX = "/api/v1/agentstudio/sandbox";
  private static final String AGENT = "/api/v1/agentstudio/agent-runtime";
  private static final String INSTANCE =
      "{\"sandboxID\":\"sbx-1\",\"templateID\":\"tpl-1\","
          + "\"envdUrl\":\"https://envd.example\",\"envdAccessToken\":\"private-envd\"}";
  private static final String MEDIA_INSTANCE =
      "{\"sandboxID\":\"sbx-1\",\"templateID\":\"tpl-9\",\"state\":\"running\","
          + "\"domain\":\"example.com\",\"trafficAccessToken\":\"traffic-1\"}";
  private MockWebServer server;
  private BailianSandboxClient client;
  @TempDir Path temporary;

  @BeforeEach
  void setUp() throws IOException {
    server = new MockWebServer();
    server.start();
    client =
        BailianSandboxClient.builder()
            .baseUrl(server.url("/").toString())
            .apiKey("platform-key")
            .requestTimeout(Duration.ofSeconds(5))
            .build();
  }

  @AfterEach
  void tearDown() throws IOException {
    client.close();
    server.shutdown();
  }

  @Test
  void enumUsesCurrentCatalogVersionOnEveryCreation() throws Exception {
    for (String version : new String[] {"first", "replacement"}) {
      String image = "registry.example/browser:" + version;
      json("{\"imageName\":\"browser\",\"imageUrl\":\"" + image + "\"}");
      json("{\"templateID\":\"tpl-1\",\"buildID\":\"build-1\"}");
      TemplateInfo template =
          client
              .templates()
              .create(
                  TemplateCreateRequest.builder()
                      .image(OfficialImage.BROWSER)
                      .name("catalog-test")
                      .cpuCount(1)
                      .memoryMB(2048)
                      .build());
      take("GET", SANDBOX + "/images/browser");
      JsonNode body = body(take("POST", SANDBOX + "/v3/templates"));
      assertEquals(image, body.path("fromImage").asText());
      assertEquals("browser", body.path("imageName").asText());
      assertEquals("tpl-1", template.id());
      assertEquals("build-1", template.buildId());
    }
  }

  @Test
  void managedTemplateUpdateKeepsExplicitHarnessAndTypedBuild() throws Exception {
    json(
        "{\"templateID\":\"tpl-1\",\"templateName\":\"更新模板\",\"version\":2,"
            + "\"builds\":[{\"buildID\":\"build-2\",\"status\":\"ready\"}]}");
    TemplateInfo updated =
        client
            .templates()
            .update(
                "tpl-1", TemplateUpdateRequest.builder().name("更新模板").harnessType("dsh").build());
    assertEquals(
        "dsh", body(take("PUT", SANDBOX + "/templates/tpl-1")).path("harnessType").asText());
    assertEquals("更新模板", updated.name());
    assertEquals(Integer.valueOf(2), updated.version());
    assertEquals("ready", updated.builds().get(0).status());
  }

  @Test
  void createSerializesTimeoutAndMetadataAndRedactsConnection() throws Exception {
    json(INSTANCE);
    SandboxHandle sandbox =
        client
            .sandboxes()
            .create(
                SandboxCreateRequest.builder()
                    .templateId("tpl-1")
                    .timeout(Duration.ofMinutes(10))
                    .metadata(Collections.singletonMap("purpose", "测试"))
                    .build());
    JsonNode body = body(take("POST", SANDBOX + "/sandboxes"));
    assertEquals(600, body.path("timeout").asInt());
    assertEquals("测试", body.at("/metadata/purpose").asText());
    assertEquals("sbx-1", sandbox.id());
    assertEquals("private-envd", sandbox.connection().envdAccessToken());
    assertFalse(sandbox.connection().toString().contains("private-envd"));
  }

  @Test
  void connectOmitsUnsetTimeoutAndUsesSecondsWhenProvided() throws Exception {
    json(INSTANCE);
    client.sandboxes().connect("sbx-1");
    assertEquals(0, body(take("POST", SANDBOX + "/sandboxes/sbx-1/connect")).size());
    json(INSTANCE);
    client
        .sandboxes()
        .connect("sbx-1", new SandboxesClient.ConnectionOptions(Duration.ofMinutes(5)));
    JsonNode body = body(take("POST", SANDBOX + "/sandboxes/sbx-1/connect"));
    assertEquals(300, body.path("timeout").asInt());
    assertFalse(body.has("lifetime"));
  }

  @Test
  void modelConfigurationNeverFallsBackToPlatformKeyOrUrl() throws Exception {
    LaunchRequest[] requests = {
      LaunchRequest.image(OfficialImage.DEEPSEEK_HARNESS).build(),
      LaunchRequest.image(OfficialImage.DEEPSEEK_HARNESS)
          .modelConfig(ModelConfig.builder().baseUrl("https://model.example/v1").build())
          .build()
    };
    for (int i = 0; i < requests.length; i++) {
      json("{\"data\":{\"instance_id\":\"ai-1\",\"operation_id\":\"op-1\"}}");
      assertEquals("op-1", client.agents().launchAsync(requests[i]).operationId());
      JsonNode body = body(take("POST", AGENT + "/instances"));
      assertEquals("deepseek-harness", body.path("image_name").asText());
      assertFalse(body.toString().contains("platform-key"));
      assertFalse(body.toString().contains(server.url("/").toString()));
      if (i == 0) assertFalse(body.has("model_config"));
      else {
        assertEquals("https://model.example/v1", body.at("/model_config/base_url").asText());
        assertFalse(body.path("model_config").has("api_key"));
      }
    }
  }

  @Test
  void sessionSubmissionAndTurnResultUseTurnProtocol() throws Exception {
    json("{\"data\":{\"turn_id\":\"ar-1\"}}");
    TurnHandle turn = client.agents().session("as-1").submit("只计算7乘8");
    assertEquals(
        "只计算7乘8", body(take("POST", AGENT + "/sessions/as-1/turns")).at("/input/0/text").asText());
    json(
        "{\"data\":{\"turn_id\":\"ar-1\",\"status\":\"SUCCEEDED\","
            + "\"output\":[{\"type\":\"text\",\"text\":\"56\"}],\"stop_reason\":\"end_turn\"}}");
    TurnResult result = turn.get();
    take("GET", AGENT + "/turns/ar-1");
    assertEquals("ar-1", result.turnId());
    assertEquals("SUCCEEDED", result.status());
    assertEquals("56", result.text());
  }

  @Test
  void sseResumesAfterCursorAndPreservesChineseDelta() throws Exception {
    server.enqueue(
        new MockResponse()
            .setHeader("Content-Type", "text/event-stream")
            .setBody(
                "data: {\"turn_id\":\"ar-1\",\"sequence\":2,\"type\":\"message.delta\"}\n\n"
                    + "data:"
                    + " {\"turn_id\":\"ar-1\",\"sequence\":3,\"type\":\"message.delta\",\"payload\":{\"delta\":\"你好\"}}\n\n"
                    + "data:"
                    + " {\"turn_id\":\"ar-1\",\"sequence\":4,\"type\":\"turn.completed\"}\n\n"));
    List<JsonNode> events = new ArrayList<>();
    try (EventSubscription stream = client.agents().turn("ar-1").subscribe(2, events::add)) {
      stream.completion().toCompletableFuture().get(5, TimeUnit.SECONDS);
      assertEquals(4, stream.lastSequence());
    }
    assertEquals(2, events.size());
    assertEquals("你好", events.get(0).at("/payload/delta").asText());
    assertEquals(
        "text/event-stream",
        take("GET", AGENT + "/turns/ar-1/events?after_seq=2").getHeader("Accept"));
    assertEquals(1, server.getRequestCount());
  }

  @Test
  void httpFailurePreservesStatusCodeAndRequestId() throws Exception {
    server.enqueue(
        new MockResponse()
            .setResponseCode(409)
            .setHeader("x-request-id", "req-1")
            .setBody("{\"error\":{\"code\":\"TEMPLATE_IN_USE\",\"message\":\"模板仍有实例\"}}"));
    SandboxApiException error =
        assertThrows(SandboxApiException.class, () -> client.templates().delete("tpl-1"));
    take("DELETE", SANDBOX + "/templates/tpl-1");
    assertEquals(409, error.httpStatus());
    assertEquals("TEMPLATE_IN_USE", error.code());
    assertEquals("req-1", error.requestId());
  }

  @Test
  void releaseWaitsForTypedOperationCompletion() throws Exception {
    json("{\"data\":{\"operation_id\":\"op-1\"}}");
    OperationHandle release = client.agents().release("ai-1");
    take("DELETE", AGENT + "/instances/ai-1");
    json(
        "{\"data\":{\"operation_id\":\"op-1\",\"instance_id\":\"ai-1\",\"status\":\"SUCCEEDED\"}}");
    assertEquals("SUCCEEDED", release.awaitInfo(Duration.ofSeconds(2)).status());
    take("GET", AGENT + "/operations/op-1");
  }

  @Test
  void templateFileMultipartPreservesChineseFilenameAndContent() throws Exception {
    Path file = temporary.resolve("配置.json");
    Files.write(file, "中文配置".getBytes(StandardCharsets.UTF_8));
    json("{\"id\":\"file-1\",\"filename\":\"配置.json\",\"status\":\"checking\"}");
    TemplateFile uploaded = client.templateFiles().upload(file);
    RecordedRequest request = take("POST", "/api/v1/agentstudio/files");
    assertTrue(request.getHeader("Content-Type").startsWith("multipart/form-data; boundary="));
    String multipart = request.getBody().readUtf8();
    assertTrue(multipart.contains("filename=\"配置.json\""));
    assertTrue(multipart.contains("sandbox_template"));
    assertTrue(multipart.contains("中文配置"));
    assertEquals("file-1", uploaded.id());
    assertEquals("checking", uploaded.status());
  }

  @Test
  void webUiOptionsDefaultToPairingAndKeepExplicitReuseChoice() {
    SandboxWebUi.Options defaults = new SandboxWebUi.Options(null, null, null, null, null);
    assertTrue(defaults.autoPairOpenClaw());
    SandboxWebUi.Options reused =
        new SandboxWebUi.Options("sbx-1", "tpl-1", null, null, null, null, null, false);
    assertFalse(reused.autoPairOpenClaw());
    assertEquals("sbx-1", reused.sandboxId());
    assertEquals("tpl-1", reused.readyTemplateId());
    assertNull(reused.cpuCount());
    SandboxWebUi.Options sized =
        new SandboxWebUi.Options(null, null, null, 4, 8192, null, null, null, null);
    assertEquals(Integer.valueOf(4), sized.cpuCount());
    assertEquals(Integer.valueOf(8192), sized.memoryMB());
    assertTrue(sized.autoPairOpenClaw());
  }

  @Test
  void officialImagesSeparateAgentAndMediaCapabilities() {
    for (OfficialImage image :
        new OfficialImage[] {OfficialImage.ARCREEL, OfficialImage.TOONFLOW, OfficialImage.COMFYUI}) {
      assertFalse(image.supportsAgent());
      assertThrows(IllegalArgumentException.class, () -> LaunchRequest.image(image));
      assertTrue(image.isMedia());
      assertTrue(image.supportsWebUi());
      assertEquals(image.imageName(), image.harnessType());
      assertTrue(image.webUiPort() > 0);
      assertFalse(image.healthPath().isEmpty());
    }
    assertEquals(1241, OfficialImage.ARCREEL.webUiPort());
    assertEquals("/health", OfficialImage.ARCREEL.healthPath());
    assertEquals(3000, OfficialImage.TOONFLOW.webUiPort());
    assertEquals("/", OfficialImage.TOONFLOW.healthPath());
    assertEquals(8188, OfficialImage.COMFYUI.webUiPort());
    assertEquals("/system_stats", OfficialImage.COMFYUI.healthPath());
    assertEquals("dsh", OfficialImage.DEEPSEEK_HARNESS.harnessType());
    assertFalse(OfficialImage.DEEPSEEK_HARNESS.isMedia());
    assertTrue(OfficialImage.DEEPSEEK_HARNESS.supportsWebUi());
    assertNotNull(LaunchRequest.image(OfficialImage.OPENCLAW).build());
    // Hermes is selected by the platform like the media images but keeps the Harness model rules.
    assertFalse(OfficialImage.HERMES.supportsAgent());
    assertThrows(IllegalArgumentException.class, () -> LaunchRequest.image(OfficialImage.HERMES));
    assertFalse(OfficialImage.HERMES.isMedia());
    assertTrue(OfficialImage.HERMES.isHermes());
    assertTrue(OfficialImage.HERMES.isServerSelected());
    assertTrue(OfficialImage.HERMES.supportsWebUi());
    assertEquals("hermes", OfficialImage.HERMES.harnessType());
    assertEquals(9119, OfficialImage.HERMES.webUiPort());
    assertEquals("/api/status", OfficialImage.HERMES.healthPath());
    for (OfficialImage image :
        new OfficialImage[] {
          OfficialImage.CODE_INTERPRETER,
          OfficialImage.BROWSER,
          OfficialImage.ALL_IN_ONE,
          OfficialImage.DEEPSEEK_HARNESS,
          OfficialImage.OPENCLAW
        }) {
      assertFalse(image.isServerSelected());
    }
    for (OfficialImage image :
        new OfficialImage[] {
          OfficialImage.CODE_INTERPRETER, OfficialImage.BROWSER, OfficialImage.ALL_IN_ONE
        }) {
      assertFalse(image.supportsWebUi());
      assertFalse(image.isMedia());
      assertNull(image.harnessType());
      assertEquals(0, image.webUiPort());
    }
  }

  @Test
  void mediaTemplateSkipsCatalogAndSubmitsHarnessType() throws Exception {
    for (OfficialImage image :
        new OfficialImage[] {OfficialImage.ARCREEL, OfficialImage.TOONFLOW, OfficialImage.COMFYUI}) {
      int before = server.getRequestCount();
      json(
          "{\"templateID\":\"tpl-9\",\"buildID\":\"build-9\",\"imageType\":\"MANAGED\","
              + "\"harnessType\":\""
              + image.harnessType()
              + "\",\"modelConfig\":{\"modelName\":\"qwen-max\",\"apiKeyConfigured\":true}}");
      TemplateInfo template =
          client
              .templates()
              .create(
                  TemplateCreateRequest.builder()
                      .image(image)
                      .name("media-test")
                      .cpuCount(4)
                      .memoryMB(8192)
                      .modelConfig(
                          ModelConfig.builder().modelId("qwen-max").apiKey("model-key").build())
                      .build());
      // No GET /images/{name}: the platform selects the media image by harnessType.
      assertEquals(before + 1, server.getRequestCount());
      JsonNode body = body(take("POST", SANDBOX + "/v3/templates"));
      assertEquals("MANAGED", body.path("imageType").asText());
      assertEquals(image.harnessType(), body.path("harnessType").asText());
      assertEquals(4, body.path("cpuCount").asInt());
      assertEquals(8192, body.path("memoryMB").asInt());
      assertFalse(body.has("fromImage"));
      assertFalse(body.has("imageName"));
      assertFalse(body.has("autoPauseTime"));
      assertFalse(body.has("maxRunningTimeout"));
      assertFalse(body.has("agentInfraConfig"));
      assertEquals("qwen-max", body.at("/modelConfig/modelName").asText());
      assertEquals("model-key", body.at("/modelConfig/apiKey").asText());
      assertFalse(body.path("modelConfig").has("baseUrl"));
      assertEquals("tpl-9", template.id());
      assertEquals("MANAGED", template.imageType());
      assertEquals(image.harnessType(), template.harnessType());
      assertEquals("qwen-max", template.modelConfig().modelName());
      assertNull(template.modelConfig().baseUrl());
      assertEquals(Boolean.TRUE, template.modelConfig().apiKeyConfigured());
    }
  }

  @Test
  void hermesTemplateSkipsCatalogAndKeepsHarnessModelRules() throws Exception {
    int before = server.getRequestCount();
    json(
        "{\"templateID\":\"tpl-9\",\"buildID\":\"build-9\",\"imageType\":\"MANAGED\","
            + "\"harnessType\":\"hermes\",\"modelConfig\":{\"modelName\":\"qwen-max\","
            + "\"baseUrl\":\"https://model.example/v1\",\"apiKeyConfigured\":true}}");
    TemplateInfo template =
        client
            .templates()
            .create(
                TemplateCreateRequest.builder()
                    .image(OfficialImage.HERMES)
                    .name("hermes-test")
                    .cpuCount(2)
                    .memoryMB(4096)
                    .modelConfig(
                        ModelConfig.builder()
                            .baseUrl("https://model.example/v1")
                            .modelId("qwen-max")
                            .apiKey("model-key")
                            .build())
                    .build());
    // No GET /images/hermes: the platform selects the image by harnessType.
    assertEquals(before + 1, server.getRequestCount());
    JsonNode body = body(take("POST", SANDBOX + "/v3/templates"));
    assertEquals("MANAGED", body.path("imageType").asText());
    assertEquals("hermes", body.path("harnessType").asText());
    assertEquals(2, body.path("cpuCount").asInt());
    assertEquals(4096, body.path("memoryMB").asInt());
    assertFalse(body.has("fromImage"));
    assertFalse(body.has("imageName"));
    assertEquals("qwen-max", body.at("/modelConfig/modelName").asText());
    assertEquals("https://model.example/v1", body.at("/modelConfig/baseUrl").asText());
    assertEquals("model-key", body.at("/modelConfig/apiKey").asText());
    assertEquals("tpl-9", template.id());
    assertEquals("MANAGED", template.imageType());
    assertEquals("hermes", template.harnessType());
    assertEquals("https://model.example/v1", template.modelConfig().baseUrl());
    // Like the other Harness images a model needs its baseUrl; the media rules do not apply.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.HERMES)
                .name("hermes-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .modelConfig(ModelConfig.builder().modelId("qwen").apiKey("k").build())
                .build());
    TemplateCreateRequest.builder()
        .image(OfficialImage.HERMES)
        .name("hermes-rules")
        .cpuCount(2)
        .memoryMB(4096)
        .autoPauseTime(Duration.ofMinutes(10))
        .build();
    assertEquals(before + 1, server.getRequestCount());
  }

  @Test
  void mediaTemplateRulesRejectLifecycleModelUrlAndMismatchedHarness() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.COMFYUI)
                .name("media-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .autoPauseTime(Duration.ofMinutes(10))
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.COMFYUI)
                .name("media-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .maxRunningTimeout(Duration.ofHours(1))
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.COMFYUI)
                .name("media-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .modelConfig(ModelConfig.builder().baseUrl("https://model.example/v1").build())
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.COMFYUI)
                .name("media-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .harnessType("toonflow")
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.BROWSER)
                .name("media-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .harnessType("comfyui")
                .build());
    // Harness templates still need a model URL next to a model name or key.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateCreateRequest.builder()
                .image(OfficialImage.DEEPSEEK_HARNESS)
                .name("harness-rules")
                .cpuCount(2)
                .memoryMB(4096)
                .modelConfig(ModelConfig.builder().modelId("qwen").build())
                .build());
    TemplateUpdateRequest.builder()
        .harnessType("arcreel")
        .modelConfig(ModelConfig.builder().modelId("qwen").apiKey("k").build())
        .build();
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateUpdateRequest.builder()
                .harnessType("arcreel")
                .autoPauseTime(Duration.ofMinutes(10))
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateUpdateRequest.builder()
                .harnessType("arcreel")
                .modelConfig(ModelConfig.builder().baseUrl("https://model.example/v1").build())
                .build());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            TemplateUpdateRequest.builder()
                .harnessType("dsh")
                .modelConfig(ModelConfig.builder().modelId("qwen").build())
                .build());
    // Without harnessType the server keeps the template's current type and validates itself.
    TemplateUpdateRequest.builder().modelConfig(ModelConfig.builder().modelId("qwen").build()).build();
    assertEquals(0, server.getRequestCount());
  }

  @Test
  void webUiOptionRulesAreRejectedBeforeAnyRequest() {
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.BROWSER,
            new SandboxWebUi.Options(null, null, null, null, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.ARCREEL,
            new SandboxWebUi.Options(null, null, null, 0, 1024, null, null, null, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.ARCREEL,
            new SandboxWebUi.Options(null, null, null, 2, null, null, null, null, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.ARCREEL,
            new SandboxWebUi.Options("sbx-1", null, null, 2, 1024, null, null, null, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.ARCREEL,
            new SandboxWebUi.Options(null, "tpl-1", null, 2, 1024, null, null, null, null)));
    // Media images use the platform model gateway.
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.ARCREEL,
            new SandboxWebUi.Options(null, null, null, 2, 1024, "https://model.example/v1", null,
                null, null)));
    // Enum-only entry of a media image needs a spec; a ready template does not.
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.ARCREEL,
            new SandboxWebUi.Options(null, null, null, null, null, null, null, null, null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.DEEPSEEK_HARNESS,
            new SandboxWebUi.Options(null, null, null, null, null, null, "qwen", null, null)));
    // Hermes keeps the Harness model rules and, like media images, needs a spec for its template.
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.HERMES,
            new SandboxWebUi.Options(null, null, null, 2, 1024, null, "qwen", "key", null)));
    assertThrows(
        IllegalArgumentException.class,
        () -> client.sandboxes().openWebUi(OfficialImage.HERMES,
            new SandboxWebUi.Options(null, null, null, null, null, null, null, null, null)));
    assertEquals(0, server.getRequestCount());
  }

  @Test
  void mediaWebUiCreatesTemplateAndInstanceWithoutInstanceTimeout() throws Exception {
    assumeTrue(nodeAvailable());
    json("{\"templateID\":\"tpl-9\",\"buildID\":\"build-9\"}");
    json("{\"templateID\":\"tpl-9\",\"buildID\":\"build-9\",\"status\":\"ready\"}");
    json(MEDIA_INSTANCE);
    json(MEDIA_INSTANCE);
    server.enqueue(new MockResponse().setResponseCode(204));
    server.enqueue(new MockResponse().setResponseCode(204));
    // The real upstream is unreachable here, so the local proxy reports failure after the
    // platform calls; the request sequence proves the media flow.
    SandboxApiException error =
        assertThrows(
            SandboxApiException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.ARCREEL,
                        new SandboxWebUi.Options(
                            null, null, null, 4, 8192, null, "qwen-max", "model-key", null)));
    assertEquals("WEB_UI_UNAVAILABLE", error.code());
    JsonNode template = body(take("POST", SANDBOX + "/v3/templates"));
    assertEquals("MANAGED", template.path("imageType").asText());
    assertEquals("arcreel", template.path("harnessType").asText());
    assertEquals(4, template.path("cpuCount").asInt());
    assertEquals(8192, template.path("memoryMB").asInt());
    assertEquals("qwen-max", template.at("/modelConfig/modelName").asText());
    assertFalse(template.path("modelConfig").has("baseUrl"));
    assertFalse(template.has("timeout"));
    take("GET", SANDBOX + "/templates/tpl-9/builds/build-9/status");
    JsonNode create = body(take("POST", SANDBOX + "/sandboxes"));
    assertEquals("tpl-9", create.path("templateID").asText());
    assertTrue(create.path("secure").asBoolean());
    // The platform owns the lifetime of media instances.
    assertFalse(create.has("timeout"));
    assertEquals("arcreel-native-web-preview", create.at("/metadata/purpose").asText());
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
    take("DELETE", SANDBOX + "/sandboxes/sbx-1");
    take("DELETE", SANDBOX + "/templates/tpl-9");
    assertEquals(6, server.getRequestCount());
  }

  @Test
  void mediaWebUiReadyTemplateCreatesInstanceWithoutSpec() throws Exception {
    assumeTrue(nodeAvailable());
    json(MEDIA_INSTANCE);
    json(MEDIA_INSTANCE);
    server.enqueue(new MockResponse().setResponseCode(204));
    SandboxApiException error =
        assertThrows(
            SandboxApiException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.TOONFLOW,
                        new SandboxWebUi.Options(null, "tpl-9", null, null, null, null, null)));
    assertEquals("WEB_UI_UNAVAILABLE", error.code());
    JsonNode create = body(take("POST", SANDBOX + "/sandboxes"));
    assertEquals("tpl-9", create.path("templateID").asText());
    assertFalse(create.has("timeout"));
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
    take("DELETE", SANDBOX + "/sandboxes/sbx-1");
    // The borrowed template is preserved.
    assertEquals(3, server.getRequestCount());
  }

  @Test
  void mediaWebUiRejectsPausedOrTokenlessSandboxBeforeStartingProxy() throws Exception {
    assumeTrue(nodeAvailable());
    json(
        "{\"sandboxID\":\"sbx-1\",\"templateID\":\"tpl-1\",\"state\":\"paused\","
            + "\"domain\":\"example.com\",\"trafficAccessToken\":\"traffic-1\"}");
    IllegalArgumentException paused =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.COMFYUI,
                        new SandboxWebUi.Options("sbx-1", null, null, null, null, null)));
    assertTrue(paused.getMessage().contains("not running"));
    json(
        "{\"sandboxID\":\"sbx-1\",\"templateID\":\"tpl-1\",\"state\":\"running\","
            + "\"domain\":\"example.com\"}");
    SandboxApiException tokenless =
        assertThrows(
            SandboxApiException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.COMFYUI,
                        new SandboxWebUi.Options("sbx-1", null, null, null, null, null)));
    assertEquals("WEB_UI_UNAVAILABLE", tokenless.code());
    assertEquals("Protected Sandbox returned no traffic access token", tokenless.getMessage());
    assertEquals(2, server.getRequestCount());
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
  }

  @Test
  void hermesWebUiCreatesHarnessTemplateAndInstanceWithoutInstanceTimeout() throws Exception {
    assumeTrue(nodeAvailable());
    json(
        "{\"templateID\":\"tpl-9\",\"buildID\":\"build-9\",\"imageType\":\"MANAGED\","
            + "\"harnessType\":\"hermes\"}");
    json("{\"templateID\":\"tpl-9\",\"buildID\":\"build-9\",\"status\":\"ready\"}");
    json(MEDIA_INSTANCE);
    json(MEDIA_INSTANCE);
    server.enqueue(new MockResponse().setResponseCode(204));
    server.enqueue(new MockResponse().setResponseCode(204));
    // The connection carries no envd URL, so the dashboard password cannot be read; the request
    // sequence proves the flow up to that point.
    SandboxApiException error =
        assertThrows(
            SandboxApiException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.HERMES,
                        new SandboxWebUi.Options(
                            null, null, null, 2, 4096, "https://model.example/v1", "qwen-max",
                            "model-key", null)));
    assertEquals("WEB_UI_UNAVAILABLE", error.code());
    JsonNode template = body(take("POST", SANDBOX + "/v3/templates"));
    assertEquals("MANAGED", template.path("imageType").asText());
    assertEquals("hermes", template.path("harnessType").asText());
    assertEquals(2, template.path("cpuCount").asInt());
    assertEquals(4096, template.path("memoryMB").asInt());
    assertEquals("qwen-max", template.at("/modelConfig/modelName").asText());
    assertEquals("https://model.example/v1", template.at("/modelConfig/baseUrl").asText());
    assertEquals("model-key", template.at("/modelConfig/apiKey").asText());
    assertFalse(template.has("timeout"));
    take("GET", SANDBOX + "/templates/tpl-9/builds/build-9/status");
    JsonNode create = body(take("POST", SANDBOX + "/sandboxes"));
    assertEquals("tpl-9", create.path("templateID").asText());
    // The platform initializes Hermes during creation and owns the instance lifetime.
    assertFalse(create.has("timeout"));
    assertEquals("hermes-native-web-preview", create.at("/metadata/purpose").asText());
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
    take("DELETE", SANDBOX + "/sandboxes/sbx-1");
    take("DELETE", SANDBOX + "/templates/tpl-9");
    assertEquals(6, server.getRequestCount());
  }

  @Test
  void hermesWebUiRejectsPausedOrTokenlessSandboxBeforeStartingProxy() throws Exception {
    assumeTrue(nodeAvailable());
    json(
        "{\"sandboxID\":\"sbx-1\",\"templateID\":\"tpl-1\",\"state\":\"paused\","
            + "\"domain\":\"example.com\",\"trafficAccessToken\":\"traffic-1\"}");
    IllegalArgumentException paused =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.HERMES,
                        new SandboxWebUi.Options("sbx-1", null, null, null, null, null)));
    assertTrue(paused.getMessage().contains("not running"));
    json(
        "{\"sandboxID\":\"sbx-1\",\"templateID\":\"tpl-1\",\"state\":\"running\","
            + "\"domain\":\"example.com\"}");
    SandboxApiException tokenless =
        assertThrows(
            SandboxApiException.class,
            () ->
                client
                    .sandboxes()
                    .openWebUi(
                        OfficialImage.HERMES,
                        new SandboxWebUi.Options("sbx-1", null, null, null, null, null)));
    assertEquals("WEB_UI_UNAVAILABLE", tokenless.code());
    assertEquals("Protected Sandbox returned no traffic access token", tokenless.getMessage());
    assertEquals(2, server.getRequestCount());
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
    take("POST", SANDBOX + "/sandboxes/sbx-1/connect");
  }

  @Test
  void mediaInstanceCreationBudgetMayExceedTheDefaultRequestTimeout() throws Exception {
    try (BailianSandboxClient shortClient =
        BailianSandboxClient.builder()
            // The canceled first attempt leaves localhost's loopback route marked as failed;
            // the literal address keeps the second attempt on a single route.
            .baseUrl("http://127.0.0.1:" + server.getPort() + "/")
            .apiKey("platform-key")
            .requestTimeout(Duration.ofSeconds(1))
            .build()) {
      SandboxCreateRequest request = SandboxCreateRequest.builder().templateId("tpl-9").build();
      server.enqueue(
          new MockResponse()
              .setHeader("Content-Type", "application/json")
              .setHeadersDelay(2, TimeUnit.SECONDS)
              .setBody(MEDIA_INSTANCE));
      SandboxApiException capped =
          assertThrows(SandboxApiException.class, () -> shortClient.sandboxes().create(request));
      assertEquals("WRITE_OUTCOME_UNKNOWN", capped.code());
      server.enqueue(
          new MockResponse()
              .setHeader("Content-Type", "application/json")
              .setHeadersDelay(2, TimeUnit.SECONDS)
              .setBody(MEDIA_INSTANCE));
      SandboxHandle sandbox = shortClient.sandboxes().create(request, Duration.ofSeconds(10));
      assertEquals("sbx-1", sandbox.id());
      assertEquals("running", sandbox.state());
      assertEquals("traffic-1", sandbox.connection().trafficAccessToken());
      assertFalse(sandbox.toString().contains("traffic-1"));
      assertThrows(
          IllegalArgumentException.class,
          () -> shortClient.sandboxes().create(request, Duration.ZERO));
    }
    assertEquals(2, server.getRequestCount());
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

  private void json(String body) {
    server.enqueue(new MockResponse().setHeader("Content-Type", "application/json").setBody(body));
  }

  private RecordedRequest take(String method, String path) throws InterruptedException {
    RecordedRequest request = server.takeRequest(5, TimeUnit.SECONDS);
    assertNotNull(request);
    assertEquals(method, request.getMethod());
    assertEquals(path, request.getPath());
    assertEquals("Bearer platform-key", request.getHeader("Authorization"));
    return request;
  }

  private static JsonNode body(RecordedRequest request) throws IOException {
    return JSON.readTree(request.getBody().readUtf8());
  }
}
