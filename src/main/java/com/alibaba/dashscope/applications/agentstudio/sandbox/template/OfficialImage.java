package com.alibaba.dashscope.applications.agentstudio.sandbox.template;

/**
 * Stable names of official images; the concrete URL and version are resolved from the official
 * catalog of the current platform environment. Media images (ArcReel, Toonflow, ComfyUI) are an
 * exception: the platform selects their image from the Harness type, so the SDK never resolves a
 * catalog URL for them.
 */
public enum OfficialImage {
  CODE_INTERPRETER("code-interpreter-v1", false, null, 0, ""),
  BROWSER("browser", false, null, 0, ""),
  ALL_IN_ONE("all-in-one", false, null, 0, ""),
  DEEPSEEK_HARNESS("deepseek-harness", true, "dsh", 0, ""),
  OPENCLAW("openclaw", true, "openclaw", 0, ""),
  ARCREEL("arcreel", false, "arcreel", 1241, "/health"),
  TOONFLOW("toonflow", false, "toonflow", 3000, "/"),
  COMFYUI("comfyui", false, "comfyui", 8188, "/system_stats");

  private final String imageName;
  private final boolean supportsAgent;
  private final String harnessType;
  private final int webUiPort;
  private final String healthPath;

  OfficialImage(
      String imageName,
      boolean supportsAgent,
      String harnessType,
      int webUiPort,
      String healthPath) {
    this.imageName = imageName;
    this.supportsAgent = supportsAgent;
    this.harnessType = harnessType;
    this.webUiPort = webUiPort;
    this.healthPath = healthPath;
  }

  public String imageName() {
    return imageName;
  }

  /** Only DeepSeek Harness and OpenClaw can be launched through the Agent entry point. */
  public boolean supportsAgent() {
    return supportsAgent;
  }

  /** Harness type submitted for MANAGED templates; null for the plain runtime images. */
  public String harnessType() {
    return harnessType;
  }

  /** Whether the platform starts the application inside the image and owns its lifecycle. */
  public boolean isMedia() {
    return webUiPort > 0;
  }

  /** Whether openWebUi can open the image; Harness and media images can, runtime images cannot. */
  public boolean supportsWebUi() {
    return supportsAgent || isMedia();
  }

  /** Fixed port of a media application's native Web UI; 0 for other images. */
  public int webUiPort() {
    return webUiPort;
  }

  /** Endpoint that answers HTTP 200 once a media application is ready; empty for other images. */
  public String healthPath() {
    return healthPath;
  }
}
