package com.alibaba.dashscope.applications.agentstudio.sandbox;

/**
 * Operation handle for a regular instance; release must be called explicitly, and closing the
 * shared client does not release the instance.
 */
public final class SandboxHandle {
  private final SandboxesClient client;
  private final String id;
  private final String templateId;
  private volatile SandboxConnection connection;
  private volatile String state;

  SandboxHandle(SandboxesClient client, SandboxInfo info) {
    this.client = client;
    id = info.id();
    templateId = info.templateId();
    connection = info.connection();
    state = info.state();
  }

  public String id() {
    return id;
  }

  String templateId() {
    return templateId;
  }

  /** Last reported platform state, such as running or paused; null when the platform omits it. */
  public String state() {
    return state;
  }

  public SandboxConnection connection() {
    return connection;
  }

  public SandboxInfo get() {
    SandboxInfo info = client.get(id);
    connection = info.connection();
    state = info.state();
    return info;
  }

  public void pause() {
    client.pause(id);
  }

  public SandboxHandle resume() {
    return resume(new SandboxesClient.ConnectionOptions());
  }

  public SandboxHandle resume(SandboxesClient.ConnectionOptions options) {
    SandboxHandle resumed = client.resume(id, options);
    connection = resumed.connection();
    state = resumed.state();
    return this;
  }

  public void release() {
    client.release(id);
  }

  @Override
  public String toString() {
    return "SandboxHandle[id=" + id + "]";
  }
}
