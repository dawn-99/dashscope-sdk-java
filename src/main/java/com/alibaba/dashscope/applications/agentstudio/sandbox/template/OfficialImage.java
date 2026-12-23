package com.alibaba.dashscope.applications.agentstudio.sandbox.template;

/**
 * Stable names of official images; the concrete URL and version are resolved from the official
 * catalog of the current platform environment. Media images (ArcReel, Toonflow, ComfyUI) and
 * Hermes are an exception: the platform selects their image from the Harness type, so the SDK
 * never resolves a catalog URL for them.
 */
public enum OfficialImage {
  CODE_INTERPRETER("code-interpreter-v1", false, null, false, 0, ""),
  BROWSER("browser", false, null, false, 0, ""),
  ALL_IN_ONE("all-in-one", false, null, false, 0, ""),
  DEEPSEEK_HARNESS("deepseek-harness", true, "dsh", false, 0, ""),
  OPENCLAW("openclaw", true, "openclaw", false, 0, ""),
  ARCREEL("arcreel", false, "arcreel", true, 1241, "/health"),
  TOONFLOW("toonflow", false, "toonflow", true, 3000, "/"),
  COMFYUI("comfyui", false, "comfyui", true, 8188, "/system_stats"),
  // The dashboard has its own password login; the SDK signs in with a password the platform
  // stores inside the instance.
  HERMES("hermes", false, "hermes", false, 9119, "/api/status");

  private final String imageName;
  private final boolean supportsAgent;
  private final String harnessType;
  private final boolean media;
  private final int webUiPort;
  private final String healthPath;

  OfficialImage(
      String imageName,
      boolean supportsAgent,
      String harnessType,
      boolean media,
      int webUiPort,
      String healthPath) {
    this.imageName = imageName;
    this.supportsAgent = supportsAgent;
    this.harnessType = harnessType;
    this.media = media;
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
    return media;
  }

  /** Whether the image is the Hermes Agent dashboard. */
  public boolean isHermes() {
    return this == HERMES;
  }

  /**
   * MANAGED images the platform selects by harnessType; the SDK submits no image URL and never
   * resolves them in the catalog. Their instances are initialized during creation and protected
   * by FC port auth.
   */
  public boolean isServerSelected() {
    return media || isHermes();
  }

  /**
   * Whether openWebUi can open the image; Harness, media and Hermes images can, runtime images
   * cannot.
   */
  public boolean supportsWebUi() {
    return supportsAgent || isServerSelected();
  }

  /** Fixed port of a platform-started application's native Web UI; 0 for other images. */
  public int webUiPort() {
    return webUiPort;
  }

  /**
   * Endpoint that answers HTTP 200 once a platform-started application is ready; empty for other
   * images.
   */
  public String healthPath() {
    return healthPath;
  }
}
