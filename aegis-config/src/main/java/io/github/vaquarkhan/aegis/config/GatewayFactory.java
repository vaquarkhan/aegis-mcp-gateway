/*
 * Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.vaquarkhan.aegis.config;

import io.github.vaquarkhan.aegis.config.approval.ApprovalWebhook;
import io.github.vaquarkhan.aegis.config.credentials.SourceCredentialProvider;
import io.github.vaquarkhan.aegis.config.credentials.StaticCredentialProvider;
import io.github.vaquarkhan.aegis.config.credentials.TokenExchangeCredentials;
import io.github.vaquarkhan.aegis.config.hooks.RemoteHook;
import io.github.vaquarkhan.aegis.config.hooks.SqlReadOnlyHook;
import io.github.vaquarkhan.aegis.config.http.HttpToolExecutor;
import io.github.vaquarkhan.aegis.config.http.HttpToolSource;
import io.github.vaquarkhan.aegis.config.http.HttpToolSpec;
import io.github.vaquarkhan.aegis.config.policy.OpaPolicy;
import io.github.vaquarkhan.aegis.config.secrets.FileSecretProvider;
import io.github.vaquarkhan.aegis.config.secrets.VaultKvSecretProvider;
import io.github.vaquarkhan.aegis.config.spi.AuditSinkFactory;
import io.github.vaquarkhan.aegis.config.spi.GovernanceHookFactory;
import io.github.vaquarkhan.aegis.config.spi.SecretProviderFactory;
import io.github.vaquarkhan.aegis.config.spi.StateStoreFactory;
import io.github.vaquarkhan.aegis.config.spi.ToolSourceFactory;
import io.github.vaquarkhan.aegis.engine.GovernanceEngine;
import io.github.vaquarkhan.aegis.engine.GovernanceSettings;
import io.github.vaquarkhan.aegis.engine.approval.ApprovalService;
import io.github.vaquarkhan.aegis.engine.approval.VrpService;
import io.github.vaquarkhan.aegis.engine.audit.AuditCheckpointPolicy;
import io.github.vaquarkhan.aegis.engine.audit.HashChainFileAuditSink;
import io.github.vaquarkhan.aegis.engine.catalog.BreakGlassContainment;
import io.github.vaquarkhan.aegis.engine.catalog.CatalogIntegrity;
import io.github.vaquarkhan.aegis.engine.catalog.DryRunSpec;
import io.github.vaquarkhan.aegis.engine.catalog.ExecutionContract;
import io.github.vaquarkhan.aegis.engine.catalog.GovernedTool;
import io.github.vaquarkhan.aegis.engine.catalog.OutputPolicy;
import io.github.vaquarkhan.aegis.engine.catalog.ResourceRule;
import io.github.vaquarkhan.aegis.engine.catalog.SignedCatalogManifest;
import io.github.vaquarkhan.aegis.engine.catalog.SignedSerial;
import io.github.vaquarkhan.aegis.engine.catalog.SignedServerCatalog;
import io.github.vaquarkhan.aegis.engine.catalog.ToolCatalog;
import io.github.vaquarkhan.aegis.engine.content.ContentGovernor;
import io.github.vaquarkhan.aegis.engine.content.ContentSettings;
import io.github.vaquarkhan.aegis.engine.control.*;
import io.github.vaquarkhan.aegis.engine.json.Json;
import io.github.vaquarkhan.aegis.engine.json.JsonLimits;
import io.github.vaquarkhan.aegis.engine.json.JsonPointer;
import io.github.vaquarkhan.aegis.engine.json.JsonValues;
import io.github.vaquarkhan.aegis.engine.model.Digests;
import io.github.vaquarkhan.aegis.engine.model.ToolClass;
import io.github.vaquarkhan.aegis.engine.model.ToolDescriptor;
import io.github.vaquarkhan.aegis.engine.observe.DecisionMetrics;
import io.github.vaquarkhan.aegis.engine.spi.AuditSink;
import io.github.vaquarkhan.aegis.engine.spi.ContentSource;
import io.github.vaquarkhan.aegis.engine.spi.CredentialProvider;
import io.github.vaquarkhan.aegis.engine.spi.DecisionListener;
import io.github.vaquarkhan.aegis.engine.spi.GovernanceHook;
import io.github.vaquarkhan.aegis.engine.spi.PolicyDecisionPoint;
import io.github.vaquarkhan.aegis.engine.spi.StateStore;
import io.github.vaquarkhan.aegis.engine.spi.ToolExecutor;
import io.github.vaquarkhan.aegis.engine.spi.ToolSource;
import io.github.vaquarkhan.aegis.engine.state.InMemoryStateStore;
import io.github.vaquarkhan.aegis.mcp.admin.AdminApi;
import io.github.vaquarkhan.aegis.mcp.client.HttpMcpClient;
import io.github.vaquarkhan.aegis.mcp.client.McpClient;
import io.github.vaquarkhan.aegis.mcp.client.McpContentSource;
import io.github.vaquarkhan.aegis.mcp.client.McpProxyToolSource;
import io.github.vaquarkhan.aegis.mcp.client.ProcessLauncher;
import io.github.vaquarkhan.aegis.mcp.client.StdioMcpClient;
import io.github.vaquarkhan.aegis.mcp.http.OutboundHttp;
import io.github.vaquarkhan.aegis.mcp.http.PinnedHttp;
import io.github.vaquarkhan.aegis.mcp.server.McpServerHandler;
import io.github.vaquarkhan.aegis.mcp.server.ServerOptions;
import io.github.vaquarkhan.aegis.mcp.server.SessionRegistry;
import io.github.vaquarkhan.aegis.observability.otlp.OtlpSpanExporter;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * Builds a {@link Gateway} from one configuration document. This is the whole adoption surface for
 * a project: write a config file, pick a front door (the gateway's own server or Knox), done. See
 * docs/CONFIGURATION.md for every key.
 */
public final class GatewayFactory {

  private static final System.Logger LOG = System.getLogger(GatewayFactory.class.getName());
  private static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
  private static final Pattern SHA256 = Pattern.compile("sha256:[0-9a-f]{64}");

  /**
   * RFC 6749 section 3.3 scope-token: NQCHAR is %x21 / %x23-5B / %x5D-7E, the same rule as route
   * scopes.
   */
  private static final Pattern ACTION_SCOPE = Pattern.compile("[\\x21\\x23-\\x5B\\x5D-\\x7E]+");

  /** Built-in hook type: an out-of-process control reached over HTTP, no Java required. */
  private static final String REMOTE_HOOK = "remote";

  /**
   * Built-in hook type: refuses a statement argument that is not a single read-only SQL statement.
   */
  private static final String SQL_READONLY_HOOK = "sql-readonly";

  private static final Set<String> BUILT_IN_HOOKS = Set.of(REMOTE_HOOK, SQL_READONLY_HOOK);
  public static final Set<String> HOST_SECTIONS = Set.of("host", "knox");

  private GatewayFactory() {}

  public static Gateway build(Path file, BuildContext ctx) throws Exception {
    Path base = file.toAbsolutePath().getParent();
    BuildContext c =
        new BuildContext(
            ctx.env(),
            base,
            ctx.clock(),
            ctx.resolver(),
            ctx.extraHooks(),
            ctx.extraAuditSink(),
            ctx.credentialOverride(),
            ctx.stateStore());
    return build(ConfigLoader.load(file), c);
  }

  public static Gateway build(Map<String, Object> raw, BuildContext callerContext)
      throws Exception {
    ConfigNode root = new ConfigNode("config", raw);
    Map<String, Object> hostSections = new LinkedHashMap<>();
    for (String h : HOST_SECTIONS) {
      root.skip(h);
      if (raw.get(h) != null) {
        hostSections.put(h, raw.get(h));
      }
    }

    // Secrets first: every later name lookup (keyEnv, tokenEnv, passwordEnv, ...) goes through the
    // one selected provider, including the host's own settings via Gateway.secrets().
    // A fresh egress binding per build: transports built below (sources, token exchange) connect
    // only after this build's egress control is bound, and only to addresses it approved.
    // Complete control is read first: every plugin lookup below (secret, hook, state, audit sink)
    // is limited to provider JARs hash-verified from completeControl.artifacts (role plugin).
    ConfigNode completeControlNode = root.child("completeControl");
    boolean completeControl = completeControlNode.bool("enabled", false);
    requirePluginDigest(completeControlNode, callerContext);
    requirePluginDigest(completeControlNode, callerContext);
    requirePluginDigest(completeControlNode, callerContext);
    List<ArtifactAdmission.Verified> pluginArtifacts =
        ArtifactAdmission.verify(completeControlNode, callerContext.baseDir());
    // HANDLE_ONLY results retained (redacted, take-once) for release outside the model; 0 = not
    // retained.
    long handleRetention = completeControlNode.integer("handleRetentionSeconds", 0);
    if (handleRetention < 0 || handleRetention > 86_400) {
      throw completeControlNode.error(
          "handleRetentionSeconds", "must be between 0 (off) and 86400");
    }
    final BuildContext ctx =
        secrets(root.child("secrets"), raw, callerContext, pluginArtifacts, completeControl)
            .withFreshEgressBinding();

    // Read here (before root.finish validates unknown keys); the key is used when the store is
    // built.
    SecretKey handleEncryptionKey = null;
    if (handleRetention > 0 && completeControlNode.has("handleEncryptionKeyEnv")) {
      byte[] handleKeyBytes =
          decodeAes256(
              requireEnv(
                  ctx,
                  completeControlNode.requiredString("handleEncryptionKeyEnv"),
                  "config.completeControl.handleEncryptionKeyEnv"),
              completeControlNode);
      handleEncryptionKey = new SecretKeySpec(handleKeyBytes, "AES");
    }

    ConfigNode gw = root.child("gateway");
    String gatewayName = gw.string("name", "aegis");

    ConfigNode access = root.child("access");
    Set<String> writeGroups = access.stringSet("writeGroups");
    Set<String> destructiveGroups = access.stringSet("destructiveGroups");
    Set<String> approverGroups = access.stringSet("approverGroups");
    // Approvers for one source only (for example a project's committee), in addition to the
    // gateway-wide approverGroups. The source ids are checked once the sources are known.
    Map<String, Set<String>> approverGroupsBySource = approverGroupsBySource(access);
    Set<String> auditVerifierGroups = access.stringSet("auditVerifierGroups");
    // Token revocation (POST adminPath/revocations/...): off unless revoker groups are named.
    Set<String> revokerGroups = access.stringSet("revokerGroups");
    // Who may release a retained HANDLE_ONLY result (POST adminPath/results/{handle}/release).
    Set<String> resultReleaseGroups = access.stringSet("resultReleaseGroups");
    long revocationRetention = access.integer("revocationRetentionSeconds", 86_400);
    if (revocationRetention < 60
        || revocationRetention > TokenRevocations.MAX_RETENTION.toSeconds()) {
      throw access.error(
          "revocationRetentionSeconds",
          "must be between 60 and "
              + TokenRevocations.MAX_RETENTION.toSeconds()
              + " (at least the identity provider's longest access token lifetime)");
    }

    ConfigNode approval = root.child("approval");
    byte[] signingKey = signingKey(approval, ctx);
    Set<ToolClass> approvalFor =
        approval.has("requiredFor")
            ? classes(approval.strings("requiredFor"), approval)
            : EnumSet.of(ToolClass.MUTATE, ToolClass.DESTRUCTIVE);
    if (approvalFor.contains(ToolClass.READ)) {
      // Rejected here, with the key path, before any state store or journal is opened.
      throw approval.error(
          "requiredFor", "must not include READ; classify the tool as MUTATE instead");
    }
    long requestTtl = approval.integer("requestTtlSeconds", 1800);
    long tokenTtl = approval.integer("tokenTtlSeconds", 600);
    if (tokenTtl < 1 || tokenTtl > ApprovalService.MAX_TOKEN_TTL.toSeconds()) {
      throw approval.error(
          "tokenTtlSeconds",
          "must be between 1 and "
              + ApprovalService.MAX_TOKEN_TTL.toSeconds()
              + "; an approver's group membership is only checked when they decide, so a token must be spent promptly");
    }
    boolean advertiseControls = approval.bool("advertiseControlArguments", true);
    boolean promoteOnRetry = approval.bool("promoteOnRetry", false);
    // How many different approvers a class needs (one unless set), for every source or per source.
    Map<ToolClass, Integer> quorum =
        quorum(approval, "quorum", approval.raw("quorum"), approvalFor);
    Map<String, Map<ToolClass, Integer>> quorumBySource = new LinkedHashMap<>();
    Map<String, Object> rawQuorumBySource = JsonValues.asObject(approval.raw("quorumBySource"));
    if (approval.raw("quorumBySource") != null && rawQuorumBySource == null) {
      throw approval.error("quorumBySource", "must be an object of source id to class to number");
    }
    if (rawQuorumBySource != null) {
      for (Map.Entry<String, Object> e : rawQuorumBySource.entrySet()) {
        quorumBySource.put(
            e.getKey(),
            quorum(approval, "quorumBySource." + e.getKey(), e.getValue(), approvalFor));
      }
    }
    // Time-boxed grants: off unless the section is present.
    ApprovalService.GrantSettings grantSettings = null;
    if (approval.has("grants")) {
      ConfigNode grantsNode = approval.child("grants");
      Set<ToolClass> grantClasses =
          grantsNode.has("classes")
              ? classes(grantsNode.strings("classes"), grantsNode)
              : EnumSet.of(ToolClass.MUTATE);
      try {
        grantSettings =
            new ApprovalService.GrantSettings(
                Duration.ofSeconds(grantsNode.integer("maxTtlSeconds", 3600)),
                (int) grantsNode.integer("maxUses", 10),
                grantClasses);
      } catch (IllegalArgumentException e) {
        throw new ConfigException(grantsNode.path() + ": " + e.getMessage());
      }
    }
    ConfigNode notifyNode = approval.child("notify");

    ConfigNode vrpNode = root.child("vrp");
    boolean vrpEnabled = vrpNode.bool("enabled", true);
    long vrpTtl = vrpNode.integer("ttlSeconds", 900);
    // Off by default: the gateway runs the dry run of a held DESTRUCTIVE call itself.
    boolean previewOnHold = vrpNode.bool("previewOnHold", false);
    if (previewOnHold && !vrpEnabled) {
      throw vrpNode.error("previewOnHold", "has no effect with vrp.enabled: false");
    }

    // ---- signed server catalog (optional, read once here, before any source is constructed, so a
    // server that is not ACTIVE is never started, never discovered and never joins the egress list)
    Map<String, SignedServerCatalog.Server> serverCatalog = null;
    Map<String, SignedServerCatalog.State> contained = Map.of();
    // Signed serials are checked against the state store once it is open (rollback protection).
    List<PendingSerial> serials = new ArrayList<>();
    // The trust anchor comes from the host, never from this file: whoever can edit the
    // configuration
    // cannot remove the requirement or swap the key. It is read from the caller's own lookup (the
    // process environment), not from the secrets source the configuration selects.
    Path requiredReviewKey = requiredCatalogKey(callerContext);
    // Deployment admission key: the admission verifier signs each remote source's attestation. Host
    // anchored like the review key (environment or JVM property, never the configuration file).
    PublicKey attestationKey = requiredAttestationKey(callerContext);
    if (completeControl && requiredReviewKey == null) {
      throw new ConfigException(
          "config.completeControl.enabled requires host-side "
              + REQUIRED_CATALOG_KEY
              + " (or the equivalent JVM property); configuration must not be able to remove or replace its trust anchor");
    }
    if (completeControl && attestationKey == null) {
      throw new ConfigException(
          "config.completeControl.enabled requires host-side "
              + REQUIRED_ATTESTATION_KEY
              + " (the deployment admission verifier's public key), so a remote source's attestation is verified,"
              + " not only shape-checked");
    }
    if (requiredReviewKey != null && !root.has("serverCatalog")) {
      throw new ConfigException(
          "config.serverCatalog is required: "
              + REQUIRED_CATALOG_KEY
              + " names a review key, so this gateway starts only with a server catalog signed by that key");
    }
    if (root.has("serverCatalog")) {
      ConfigNode sc = root.child("serverCatalog");
      Path catalogPublicKey = ctx.baseDir().resolve(sc.requiredString("publicKeyFile"));
      PublicKey catalogVerificationKey;
      try {
        catalogVerificationKey = SignedCatalogManifest.readPublicKey(catalogPublicKey);
        if (requiredReviewKey != null) {
          PublicKey anchoredKey = SignedCatalogManifest.readPublicKey(requiredReviewKey);
          if (!Arrays.equals(anchoredKey.getEncoded(), catalogVerificationKey.getEncoded())) {
            throw sc.error(
                "publicKeyFile", "is not the review key named by " + REQUIRED_CATALOG_KEY);
          }
          // Verify with the key loaded from the host anchor, not a second read of a
          // configuration-controlled pathname after comparing it (no key-swap TOCTOU).
          catalogVerificationKey = anchoredKey;
        }
      } catch (IOException e) {
        throw new ConfigException(
            sc.path()
                + ": cannot read the review key required by "
                + REQUIRED_CATALOG_KEY
                + ": "
                + e.getMessage(),
            e);
      }
      try {
        SignedServerCatalog.Loaded loaded =
            SignedServerCatalog.loadWithSerial(
                ctx.baseDir().resolve(sc.requiredString("file")),
                ctx.baseDir()
                    .resolve(sc.string("signatureFile", sc.requiredString("file") + ".sig")),
                catalogVerificationKey,
                gatewayName);
        serverCatalog = loaded.servers();
        serials.add(
            new PendingSerial(SignedServerCatalog.KIND, loaded.serial(), sc.path() + ".file"));
      } catch (IOException e) {
        throw new ConfigException(sc.path() + ": " + e.getMessage(), e);
      }
      if (sc.has("breakGlass")) {
        ConfigNode bg = sc.child("breakGlass");
        Path bgPublicKey = ctx.baseDir().resolve(bg.requiredString("publicKeyFile"));
        BreakGlassContainment.Order order;
        try {
          // The incident key is held apart from the review key: one person with one key must
          // not be able to both review servers in and use the emergency path.
          if (Arrays.equals(
              SignedCatalogManifest.readPublicKey(bgPublicKey).getEncoded(),
              catalogVerificationKey.getEncoded())) {
            throw bg.error(
                "publicKeyFile", "must be a different key from serverCatalog.publicKeyFile");
          }
          order =
              BreakGlassContainment.load(
                  ctx.baseDir().resolve(bg.requiredString("file")),
                  ctx.baseDir()
                      .resolve(bg.string("signatureFile", bg.requiredString("file") + ".sig")),
                  bgPublicKey,
                  gatewayName,
                  ctx.clock().instant());
        } catch (IOException e) {
          throw new ConfigException(bg.path() + ": " + e.getMessage(), e);
        }
        serials.add(
            new PendingSerial(BreakGlassContainment.KIND, order.serial(), bg.path() + ".file"));
        for (String id : order.servers().keySet()) {
          if (!serverCatalog.containsKey(id)) {
            // A typo would leave the intended server running: refuse instead.
            throw bg.error(
                "file", "names server '" + id + "', which the server catalog does not list");
          }
        }
        contained = order.servers();
        LOG.log(
            System.Logger.Level.WARNING,
            "break-glass order for incident '"
                + order.incident()
                + "' (valid "
                + order.notBefore()
                + " to "
                + order.notAfter()
                + ") contains "
                + contained);
      }
    }

    // ---- sources first (their hosts join the egress allow list)
    List<SourceBuild> sources = new ArrayList<>();
    Set<String> ids = new LinkedHashSet<>();
    for (ConfigNode s : root.children("sources")) {
      SignedServerCatalog.Server record = null;
      if (serverCatalog != null) {
        String sid = s.requiredString("id");
        if (!ids.add(sid)) {
          throw new ConfigException(s.path() + ".id duplicate source id '" + sid + "'");
        }
        record = serverCatalog.get(sid);
        if (record == null) {
          throw new ConfigException(
              s.path() + ".id source '" + sid + "' is not listed in the signed server catalog");
        }
        SignedServerCatalog.State state = contained.getOrDefault(sid, record.state());
        if (state != SignedServerCatalog.State.ACTIVE) {
          // Not parsed, not constructed, not discovered: only its id was read.
          s.skipAll();
          LOG.log(
              System.Logger.Level.WARNING,
              "server catalog: source '"
                  + sid
                  + "' is "
                  + state
                  + (contained.containsKey(sid) ? " by break-glass order" : "")
                  + "; it is not started");
          continue;
        }
        String digest = sourceDigest(s.values());
        if (!digest.equals(record.sourceDigest())) {
          throw new ConfigException(
              s.path()
                  + " differs from the configuration reviewed in the signed server"
                  + " catalog (this block is "
                  + digest
                  + ")");
        }
      }
      SourceBuild sb = source(s, ctx, completeControl, attestationKey);
      if (record != null) {
        sb.signedNames = record.pins().keySet();
      } else if (!ids.add(sb.id)) {
        throw new ConfigException(s.path() + ".id duplicate source id '" + sb.id + "'");
      }
      sources.add(sb);
    }
    for (String sid : approverGroupsBySource.keySet()) {
      // A misspelled id would silently leave that source with no approvers of its own.
      if (!ids.contains(sid)) {
        throw access.error(
            "approverGroupsBySource." + sid, "names a source id that is not declared in sources");
      }
    }
    for (String sid : quorumBySource.keySet()) {
      // A misspelled id would silently leave that source with the gateway-wide quorum.
      if (!ids.contains(sid)) {
        throw approval.error(
            "quorumBySource." + sid, "names a source id that is not declared in sources");
      }
    }
    if (sources.isEmpty()) {
      throw new ConfigException(
          serverCatalog == null
              ? "config.sources must list at least one tool source"
              : "config.sources has no source that the signed server catalog lets start");
    }

    // ---- egress
    ConfigNode egress = root.child("egress");
    List<String> allowHosts = new ArrayList<>(egress.strings("allowHosts"));
    Set<String> schemes = new LinkedHashSet<>(egress.strings("schemes"));
    if (schemes.isEmpty()) {
      schemes.add("https");
    }
    for (SourceBuild sb : sources) {
      for (URI u : sb.declaredEndpoints) {
        allowHosts.add(u.getHost()); // union of source endpoints and operator list (0.1 rule)
        schemes.add(u.getScheme().toLowerCase(Locale.ROOT));
      }
    }
    // O-8 A: optional forward proxy. Every pinned transport tunnels through it with HTTP CONNECT;
    // the
    // proxy host itself must be on the allow list, and the target is still checked by the egress
    // control.
    PinnedHttp.Proxy egressProxy = null;
    if (egress.has("proxy")) {
      ConfigNode px = egress.child("proxy");
      String proxyHost = px.requiredString("host");
      long proxyPort = px.integer("port", 3128);
      if (proxyPort < 1 || proxyPort > 65_535) {
        throw px.error("port", "must be between 1 and 65535");
      }
      allowHosts.add(proxyHost);
      // Optional authenticated proxy (P-5). The value comes from the secrets source: either a full
      // Proxy-Authorization header value (credentialEnv) or a username/password pair encoded as
      // Basic.
      String credential = null;
      if (px.has("credentialEnv")) {
        credential =
            requireEnv(ctx, px.requiredString("credentialEnv"), px.path() + ".credentialEnv");
      } else if (px.has("usernameEnv") || px.has("passwordEnv")) {
        String user = requireEnv(ctx, px.requiredString("usernameEnv"), px.path() + ".usernameEnv");
        String pass = requireEnv(ctx, px.requiredString("passwordEnv"), px.path() + ".passwordEnv");
        credential =
            "Basic "
                + Base64.getEncoder()
                    .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
      }
      egressProxy = new PinnedHttp.Proxy(proxyHost, (int) proxyPort, credential);
    }
    // Off unless set: keep-alive reuse only for the exact address pin approved on that call (S8).
    boolean reuseConnections = egress.bool("reuseConnections", false);
    EgressGuard egressGuard =
        new EgressGuard(allowHosts, egress.strings("allowCidrs"), schemes, ctx.resolver());
    // Every gateway-built outbound transport (MCP and HTTP sources, token exchange, providers that
    // use BuildContext.outbound) pins its connection to the answers this guard checked.
    ctx.egressBinding().bind(egressGuard, egressProxy, reuseConnections);
    // approval.notify: where approvers are told about requests. Checked like every other
    // destination, so an endpoint the egress rules do not allow stops startup.
    URI notifyUrl = null;
    byte[] notifyKey = null;
    Duration notifyTimeout = Duration.ofMillis(notifyNode.integer("timeoutMs", 2000));
    String notifyConsoleUrl = null;
    if (notifyNode.has("url")) {
      try {
        notifyUrl = new URI(notifyNode.requiredString("url"));
      } catch (URISyntaxException e) {
        throw notifyNode.error("url", "must be a URI");
      }
      String notifyHost = notifyUrl.getHost() == null ? "" : notifyUrl.getHost();
      boolean loopback =
          notifyHost.equals("localhost")
              || notifyHost.equals("127.0.0.1")
              || notifyHost.equals("[::1]");
      if (!"https".equals(notifyUrl.getScheme())
          && !("http".equals(notifyUrl.getScheme()) && loopback)) {
        throw notifyNode.error("url", "must be https (http only for a loopback address)");
      }
      String why = egressGuard.check(notifyUrl);
      if (why != null) {
        throw notifyNode.error("url", "is not allowed by config.egress: " + why);
      }
      notifyKey =
          requireEnv(ctx, notifyNode.requiredString("keyEnv"), notifyNode.path() + ".keyEnv")
              .getBytes(StandardCharsets.UTF_8);
      if (notifyKey.length < 32) {
        throw notifyNode.error("keyEnv", "names a key shorter than 32 bytes");
      }
      if (notifyTimeout.toMillis() < 100 || notifyTimeout.toMillis() > 30_000) {
        throw notifyNode.error("timeoutMs", "must be between 100 and 30000");
      }
      if (notifyNode.has("consoleUrl")) {
        notifyConsoleUrl = parseNotifyConsoleUrl(notifyNode);
      }
    } else if (notifyNode.has("keyEnv")
        || notifyNode.has("timeoutMs")
        || notifyNode.has("consoleUrl")) {
      throw notifyNode.error("url", "is required when approval.notify is configured");
    }
    boolean checkArgumentUrls = egress.bool("checkArgumentUrls", true);
    // A token endpoint receives every caller's access token, so it must be an allowed destination.
    for (SourceBuild sb : sources) {
      if (sb.exchange != null) {
        String why = egressGuard.check(sb.exchange.tokenEndpoint());
        if (why != null) {
          throw new ConfigException(
              "config.sources."
                  + sb.id
                  + ".credentials.tokenEndpoint is not allowed by config.egress: "
                  + why);
        }
      }
    }

    // ---- policy
    ConfigNode policy = root.child("policy");
    List<PolicyDecisionPoint> pdps = new ArrayList<>();
    List<RulePolicy.Rule> rules = new ArrayList<>();
    for (ConfigNode r : policy.children("rules")) {
      rules.add(
          new RulePolicy.Rule(
              r.requiredString("id"),
              choice(r, "effect", "ALLOW", RulePolicy.Effect.class),
              r.stringSet("groups"),
              r.stringSet("actors"),
              r.strings("tools"),
              r.has("classes") ? classes(r.strings("classes"), r) : Set.of(),
              r.strings("resources")));
    }
    if (!rules.isEmpty()) {
      pdps.add(new RulePolicy(rules));
    }
    ConfigNode opa = policy.child("opa");
    if (opa.has("url")) {
      Map<String, String> h = new LinkedHashMap<>();
      String tokenEnv = opa.string("tokenEnv", null);
      if (tokenEnv != null) {
        h.put("Authorization", "Bearer " + requireEnv(ctx, tokenEnv, opa.path() + ".tokenEnv"));
      }
      // The OPA call carries governance data off-host on every decision, so it passes the same
      // URL shape and egress checks as the remote hook and the OTLP exporter, once, at startup.
      URI opaUrl = endpoint(opa, "url");
      String why = egressGuard.check(opaUrl);
      if (why != null) {
        throw opa.error("url", "is not allowed by config.egress: " + why);
      }
      Duration opaTimeout = Duration.ofMillis(opa.integer("timeoutMs", 2000));
      pdps.add(
          new OpaPolicy(
              opaUrl,
              opaTimeout,
              opa.bool("includeArguments", false),
              h,
              new PinnedHttp(egressGuard::pin, opaTimeout, null, egressProxy, reuseConnections)));
    }
    if (pdps.isEmpty()) {
      throw new ConfigException(
          "config.policy needs at least one rule or an opa endpoint (default is deny-all)");
    }
    PolicyDecisionPoint pdp = pdps.size() == 1 ? pdps.get(0) : RulePolicy.allOf(pdps);

    List<ScopeRule> scopes = new ArrayList<>();
    for (ConfigNode s : root.children("scopes")) {
      scopes.add(new ScopeRule(s.stringSet("groups"), s.strings("resources")));
    }

    ConfigNode rl = root.child("rateLimits");
    ConfigNode costs = rl.child("costs");
    // Team quotas: one shared per-minute budget per IdP group (all members together), in the shared
    // state store.
    ConfigNode groupRates = rl.child("perGroupPerMinute");
    Map<String, Long> perGroup = new LinkedHashMap<>();
    for (String g : new ArrayList<>(groupRates.values().keySet())) {
      long n = groupRates.integer(g, 0);
      if (n < 1) {
        throw groupRates.error(g, "must be a positive per-minute limit");
      }
      perGroup.put(g, n);
    }
    List<ValueBudget.Rule> valueBudgetRules = new ArrayList<>();
    for (ConfigNode vb : rl.children("valueBudgets")) {
      String toolName = vb.requiredString("tool");
      String ptrText = vb.requiredString("pointer");
      JsonPointer ptr;
      try {
        ptr = JsonPointer.parse(ptrText);
      } catch (IllegalArgumentException e) {
        throw vb.error("pointer", e.getMessage());
      }
      long maxPerHour = vb.integer("maxPerHour", 0);
      if (maxPerHour < 1) {
        throw vb.error("maxPerHour", "must be a positive hourly limit");
      }
      Long missingCost = null;
      if (vb.has("missingCost")) {
        long mc = vb.integer("missingCost", -1);
        if (mc < 0) {
          throw vb.error("missingCost", "must be a non-negative integer");
        }
        missingCost = mc;
      }
      try {
        valueBudgetRules.add(new ValueBudget.Rule(toolName, ptr, maxPerHour, missingCost));
      } catch (IllegalArgumentException e) {
        throw new ConfigException(vb.path() + ": " + e.getMessage(), e);
      }
    }
    ValueBudget valueBudget;
    try {
      valueBudget = new ValueBudget(valueBudgetRules);
    } catch (IllegalArgumentException e) {
      throw rl.error("valueBudgets", e.getMessage());
    }
    RateLimiter rate =
        new RateLimiter(
            rl.integer("perCallerPerMinute", 0),
            rl.integer("perCallerPerToolPerMinute", 0),
            rl.integer("budgetPerHour", 0),
            costs.integer("READ", 1),
            costs.integer("MUTATE", 5),
            costs.integer("DESTRUCTIVE", 20),
            perGroup);

    ConfigNode br = root.child("breaker");
    CircuitBreakers breakers =
        new CircuitBreakers(
            (int) br.integer("failureThreshold", 5),
            br.integer("openSeconds", 30) * 1000,
            ctx.clock());

    ConfigNode scr = root.child("screening");
    List<String> phrases =
        scr.has("phrases") ? scr.strings("phrases") : InjectionScreen.DEFAULT_PHRASES;
    InjectionScreen argScreen =
        new InjectionScreen(controlMode(scr, "mode"), phrases, scr.bool("decodeBase64", true));
    InjectionScreen defScreen =
        new InjectionScreen(controlMode(scr, "toolDefinitions"), phrases, true);
    // Resources and prompts enter the model's context directly: screened like tool definitions.
    InjectionScreen contentScreen = new InjectionScreen(controlMode(scr, "content"), phrases, true);
    // Tool RESULTS enter the model's context too. Default AUDIT: a match is journaled and the
    // result
    // passes, because withholding a legitimate result after the backend already acted is the
    // costlier
    // mistake; operators switch to ENFORCE once the journal shows no false positives.
    ControlMode resultsMode;
    try {
      // ENFORCE by default everywhere (O-2 B): a backend result carrying an injection phrase is
      // withheld. Operators who want to observe first set AUDIT explicitly. Complete control
      // refuses OFF.
      resultsMode = ControlMode.parse(scr.string("results", "ENFORCE"));
    } catch (IllegalArgumentException e) {
      throw scr.error("results", "must be ENFORCE, AUDIT or OFF");
    }
    if (completeControl && resultsMode == ControlMode.OFF) {
      throw scr.error("results", "must not be OFF when completeControl.enabled is true");
    }
    InjectionScreen resultScreen = new InjectionScreen(resultsMode, phrases, true);

    ConfigNode out = root.child("output");
    List<String> redact = new ArrayList<>();
    if (out.bool("useDefaultRedactions", true)) {
      redact.addAll(OutputGuard.DEFAULT_REDACTIONS);
    }
    // Opt-in personal-data patterns (email, phone, payment card, US SSN, IBAN); on by default in
    // complete control.
    if (out.bool("redactPii", completeControl)) {
      redact.addAll(OutputGuard.PII_REDACTIONS);
    }
    redact.addAll(out.strings("redact"));
    // Binary tool output (image/audio data, blobs) is opaque to redaction and screening: off unless
    // allowed.
    OutputGuard outputGuard =
        new OutputGuard(
            (int) out.integer("maxBytes", 1 << 20),
            redact,
            out.bool("allowBinary", false),
            resultScreen,
            out.bool("redactHighEntropy", false));

    List<HookBinding> hooks = new ArrayList<>();
    for (ConfigNode h : root.children("hooks")) {
      String type = h.requiredString("type");
      GovernanceHook hook;
      if (BUILT_IN_HOOKS.contains(type)) {
        if (provider(GovernanceHookFactory.class, type, GovernanceHookFactory::type).isPresent()) {
          // Refuse rather than silently prefer one of them: the operator would have no way to
          // tell which control is actually running.
          throw new ConfigException(
              h.path()
                  + ".type '"
                  + type
                  + "' is built in, but a GovernanceHookFactory on the classpath also claims it; rename that factory");
        }
        ConfigNode hs = h.child("settings");
        hook =
            REMOTE_HOOK.equals(type)
                ? remoteHook(ctx, hs, egressGuard, egressProxy, reuseConnections)
                : sqlReadOnlyHook(hs);
      } else {
        GovernanceHookFactory f =
            provider(
                    GovernanceHookFactory.class,
                    type,
                    GovernanceHookFactory::type,
                    pluginArtifacts,
                    completeControl)
                .orElseThrow(
                    () -> new ConfigException(h.path() + ".type unknown hook type '" + type + "'"));
        hook = f.create(h.child("settings"));
        if (hook == null) {
          throw new ConfigException(
              h.path() + ".type hook factory '" + type + "' produced no hook");
        }
      }
      Set<GovernanceHook.Operation> operations = EnumSet.noneOf(GovernanceHook.Operation.class);
      for (String o : h.strings("operations")) {
        try {
          operations.add(GovernanceHook.Operation.valueOf(o.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
          throw h.error(
              "operations", "must name TOOL_CALL, RESOURCE_READ, PROMPT_GET or COMPLETION");
        }
      }
      ControlMode hookMode = controlMode(h, "mode");
      long timeoutMs = h.integer("timeoutMs", HookBinding.DEFAULT_TIMEOUT.toMillis());
      if (timeoutMs < 0 || timeoutMs > HookBinding.MAX_TIMEOUT.toMillis()) {
        throw h.error(
            "timeoutMs",
            "must be between 0 (unbounded, in-thread) and " + HookBinding.MAX_TIMEOUT.toMillis());
      }
      hooks.add(
          new HookBinding(
              hook,
              hookMode,
              operations,
              h.strings("methods"),
              h.stringSet("groups"),
              h.stringSet("sources"),
              Duration.ofMillis(timeoutMs)));
    }
    // Host-supplied hooks (a Knox provider, an embedding application) always enforce, for every
    // operation: a host that compiled a control in did not ask for it to be advisory.
    for (GovernanceHook extra : ctx.extraHooks()) {
      hooks.add(HookBinding.enforceAll(extra));
    }

    ConfigNode audit = root.child("audit");
    String auditFile = audit.requiredString("file");
    boolean auditFsync = audit.bool("fsync", true);
    boolean auditArgs = audit.bool("includeArguments", false);
    // Additional destinations (SIEM, bus, cloud log) through the AuditSinkFactory SPI. Every sink
    // receives every record after the journal, and any failure fails the call closed.
    List<AuditSink> extraSinks = new ArrayList<>();
    for (ConfigNode sinkNode : audit.children("sinks")) {
      String sinkType = sinkNode.requiredString("type");
      AuditSinkFactory f =
          provider(
                  AuditSinkFactory.class,
                  sinkType,
                  AuditSinkFactory::type,
                  pluginArtifacts,
                  completeControl)
              .orElseThrow(
                  () ->
                      new ConfigException(
                          sinkNode.path()
                              + ".type unknown or unadmitted audit sink type '"
                              + sinkType
                              + "' (add an AuditSinkFactory provider jar)"));
      AuditSink created = f.create(sinkNode.child("settings"), ctx);
      if (created == null) {
        throw new ConfigException(
            sinkNode.path() + ".type provider '" + sinkType + "' produced no sink");
      }
      extraSinks.add(created);
    }
    // Head export: absent means none. The file belongs on storage the journal writer cannot
    // rewrite.
    AuditCheckpointPolicy auditCheckpoints = null;
    if (audit.has("checkpoint")) {
      ConfigNode cpNode = audit.child("checkpoint");
      String cpFile = cpNode.requiredString("file");
      long everyRecords = cpNode.integer("everyRecords", 100);
      long everySeconds = cpNode.integer("everySeconds", 60);
      if (everyRecords < 1 || everyRecords > 1_000_000) {
        throw cpNode.error("everyRecords", "must be between 1 and 1000000");
      }
      if (everySeconds < 0 || everySeconds > 86_400) {
        throw cpNode.error("everySeconds", "must be between 0 (no timer) and 86400");
      }
      Path cpPath = ctx.baseDir().resolve(cpFile).toAbsolutePath().normalize();
      if (cpPath.equals(ctx.baseDir().resolve(auditFile).toAbsolutePath().normalize())) {
        throw cpNode.error("file", "must not be the audit journal itself");
      }
      PrivateKey cpKey = null;
      String cpKeyFile = cpNode.string("signingKeyFile", null);
      if (cpKeyFile != null) {
        // O-11 C: each exported head is signed, so a rewritten journal plus a regenerated
        // checkpoint
        // file cannot carry valid signatures without this key (kept off the journal host).
        try {
          cpKey = SignedCatalogManifest.readPrivateKey(ctx.baseDir().resolve(cpKeyFile));
        } catch (IOException e) {
          throw cpNode.error(
              "signingKeyFile", "cannot be read as an Ed25519 private key: " + e.getMessage());
        }
      }
      auditCheckpoints =
          new AuditCheckpointPolicy(
              cpPath, everyRecords, Duration.ofSeconds(everySeconds), ctx.clock(), cpKey);
    }

    ConfigNode cat = root.child("catalog");
    String pinFile = cat.string("pinFile", null);
    Map<String, String> pins = new TreeMap<>(cat.stringMap("pins"));
    if (cat.has("manifest")) {
      // Signed pins are authoritative like configuration pins: no run-time acceptance overrides
      // them.
      ConfigNode mf = cat.child("manifest");
      Path manifestFile = ctx.baseDir().resolve(mf.requiredString("file"));
      Path signatureFile =
          ctx.baseDir().resolve(mf.string("signatureFile", mf.requiredString("file") + ".sig"));
      Path publicKeyFile = ctx.baseDir().resolve(mf.requiredString("publicKeyFile"));
      Map<String, String> signed;
      try {
        SignedCatalogManifest.Loaded loaded =
            SignedCatalogManifest.loadWithSerial(
                manifestFile, signatureFile, publicKeyFile, gatewayName);
        signed = loaded.pins();
        serials.add(
            new PendingSerial(
                SignedCatalogManifest.SERIAL_KIND, loaded.serial(), mf.path() + ".file"));
      } catch (IOException e) {
        throw new ConfigException(mf.path() + ": " + e.getMessage(), e);
      }
      for (Map.Entry<String, String> e : signed.entrySet()) {
        String inline = pins.putIfAbsent(e.getKey(), e.getValue());
        if (inline != null && !inline.equals(e.getValue())) {
          throw cat.error(
              "pins", "pins '" + e.getKey() + "' differently from the signed manifest; remove one");
        }
      }
      LOG.log(
          System.Logger.Level.INFO,
          "catalog: " + signed.size() + " signed pins loaded from " + manifestFile);
    }
    CatalogIntegrity.Mode catalogMode =
        choice(
            cat,
            "mode",
            serverCatalog == null ? "TOFU" : "REQUIRE_PINS",
            CatalogIntegrity.Mode.class);
    if (serverCatalog != null) {
      // With a signed server catalog only signed pins may activate a definition: no first-sight
      // trust, no learned pin file, no run-time acceptance.
      if (catalogMode != CatalogIntegrity.Mode.REQUIRE_PINS) {
        throw cat.error("mode", "must be REQUIRE_PINS when serverCatalog is configured");
      }
      if (pinFile != null) {
        throw cat.error(
            "pinFile",
            "must not be set when serverCatalog is configured (pins come from the signed catalog)");
      }
      Set<String> signedKeys = new HashSet<>();
      for (SourceBuild sb : sources) {
        for (Map.Entry<String, String> e : serverCatalog.get(sb.id).pins().entrySet()) {
          signedKeys.add(e.getKey());
          String other = pins.putIfAbsent(e.getKey(), e.getValue());
          if (other != null && !other.equals(e.getValue())) {
            throw cat.error(
                "pins",
                "pins '" + e.getKey() + "' differently from the signed server catalog; remove one");
          }
        }
      }
      // An inline or manifest pin the signed catalog does not carry would let the configuration
      // vouch for a definition on its own. Tools are also filtered per source at bind time, but
      // prompt pins are not source-bound, so this check is what keeps them signed-only.
      for (String key : pins.keySet()) {
        if (!signedKeys.contains(key)) {
          throw cat.error(
              "pins",
              "pins '"
                  + key
                  + "', which the signed server catalog does not pin for an"
                  + " ACTIVE server; with serverCatalog every pin must come from the signed catalog");
        }
      }
    }
    CatalogIntegrity integrity;
    try {
      integrity =
          new CatalogIntegrity(
              catalogMode,
              pins,
              pinFile == null ? null : ctx.baseDir().resolve(pinFile),
              serverCatalog != null);
    } catch (IllegalArgumentException e) {
      throw new ConfigException(cat.path() + ": " + e.getMessage(), e);
    }
    boolean acceptNew = cat.bool("acceptNewToolsAfterStart", false);
    boolean failOnSourceError = cat.bool("failOnSourceError", true);
    long refreshSeconds = cat.integer("refreshSeconds", 0);

    ConfigNode server = root.child("server");
    ServerOptions serverOptions;
    try {
      serverOptions =
          new ServerOptions(
              server.string("name", gatewayName),
              server.string("version", null),
              new LinkedHashSet<>(server.strings("versions")),
              server.bool("legacySessions", true),
              server.stringSet("allowedOrigins"),
              server.integer("toolsListTtlMs", 0),
              server.string("instructions", null),
              JsonLimits.DEFAULT.withMaxBytes((int) server.integer("maxRequestBytes", 1 << 20)),
              // The calling system's request id header (a model gateway's prompt-log id), journaled
              // as correlationId. Off unless named.
              server.string("correlationHeader", null));
    } catch (IllegalArgumentException e) {
      throw new ConfigException(server.path() + ": " + e.getMessage(), e);
    }
    long sessionIdle = server.integer("sessionIdleSeconds", 1800) * 1000;
    int maxSessions = (int) server.integer("maxSessions", 10_000);

    DecisionMetrics metrics =
        root.child("metrics").bool("enabled", true) ? new DecisionMetrics() : null;

    // Tracing is off unless configured: an absent section must never start a background exporter or
    // open a connection to anything.
    // The exporter starts a thread, so it is only constructed after the whole document validated.
    ConfigNode otlp = root.child("tracing").child("otlp");
    Supplier<OtlpSpanExporter> tracerFactory = null;
    if (otlp.has("endpoint")) {
      URI otlpUrl;
      try {
        otlpUrl = new URI(otlp.requiredString("endpoint"));
      } catch (URISyntaxException e) {
        throw otlp.error("endpoint", "must be a URI, for example http://collector:4318/v1/traces");
      }
      String why = egressGuard.check(otlpUrl);
      if (why != null) {
        throw otlp.error("endpoint", "is not allowed by config.egress: " + why);
      }
      Map<String, String> otlpHeaders = new LinkedHashMap<>(otlp.stringMap("headers"));
      String otlpTokenEnv = otlp.string("tokenEnv", null);
      if (otlpTokenEnv != null) {
        otlpHeaders.put(
            "Authorization", "Bearer " + requireEnv(ctx, otlpTokenEnv, otlp.path() + ".tokenEnv"));
      }
      Duration otlpTimeout = Duration.ofMillis(otlp.integer("timeoutMs", 5000));
      String otlpService = otlp.string("serviceName", gatewayName);
      int otlpQueue = (int) otlp.integer("maxQueue", 2048);
      int otlpBatch = (int) otlp.integer("batchSize", 128);
      long otlpFlush = otlp.integer("flushMs", 2000);
      PinnedHttp otlpTransport =
          new PinnedHttp(egressGuard::pin, otlpTimeout, null, egressProxy, reuseConnections);
      tracerFactory =
          () ->
              new OtlpSpanExporter(
                  otlpUrl,
                  otlpTimeout,
                  otlpHeaders,
                  otlpService,
                  otlpQueue,
                  otlpBatch,
                  otlpFlush,
                  otlpTransport);
    }

    // State is selected once for the whole gateway, after every other section has been read, so a
    // configuration error elsewhere never leaves a durable store open or locked. A BuildContext
    // override wins so Knox or an embedding host can provide its own shared store. The default
    // stays
    // in-memory and one-replica; durable providers are optional ServiceLoader modules selected
    // explicitly by state.type.
    ConfigNode stateNode = root.child("state");
    StateStore state;
    AutoCloseable stateResource = null;
    boolean durableState;
    if (ctx.stateStore() != null) {
      stateNode.skip("type");
      stateNode.skip("maxEntries");
      stateNode.skip("settings");
      state = ctx.stateStore();
      durableState = true; // the host owns this store's durability and sharing (Knox, embedders)
    } else {
      String stateType = stateNode.string("type", "memory").toLowerCase(Locale.ROOT);
      durableState = !"memory".equals(stateType);
      if (completeControl && !durableState) {
        // O-3 A: approvals, nonces, revocations and the signed-serial high-water mark must survive
        // a
        // restart and be shared by every replica; an in-memory store makes a revoked token valid
        // again.
        throw stateNode.error(
            "type",
            "must be a durable, shared store (derby-local, postgres or a host-provided"
                + " store) when completeControl.enabled is true");
      }
      int maxEntries = (int) stateNode.integer("maxEntries", 1_000_000);
      ConfigNode stateSettings = stateNode.child("settings");
      if ("memory".equals(stateType)) {
        stateSettings.finish();
        state = new InMemoryStateStore(ctx.clock(), maxEntries);
      } else {
        StateStoreFactory factory =
            provider(
                    StateStoreFactory.class,
                    stateType,
                    StateStoreFactory::type,
                    pluginArtifacts,
                    completeControl)
                .orElseThrow(
                    () ->
                        new ConfigException(
                            stateNode.path()
                                + ".type unknown state provider '"
                                + stateType
                                + "' (built-in: memory; add a StateStoreFactory provider jar for durable state)"));
        try {
          state = factory.create(stateSettings, ctx);
        } catch (ConfigException e) {
          throw e;
        } catch (Exception e) {
          throw new ConfigException(
              stateNode.path()
                  + ".settings could not open state provider '"
                  + stateType
                  + "': "
                  + e.getMessage(),
              e);
        }
        if (state == null) {
          throw new ConfigException(
              stateNode.path() + ".type provider '" + stateType + "' produced no state store");
        }
        stateResource = state instanceof AutoCloseable c ? c : null;
      }
    }

    try {
      root.finish(); // unknown keys anywhere are fatal
      // Rollback protection: a signed document older than one this gateway already accepted is
      // refused. Durable state (derby-local, postgres) keeps the record across restarts.
      for (PendingSerial p : serials) {
        try {
          SignedSerial.accept(state, p.kind(), gatewayName, p.serial(), p.path());
        } catch (IOException e) {
          throw new ConfigException(e.getMessage(), e);
        }
      }
    } catch (RuntimeException e) {
      closeStateAfterFailedBuild(stateResource, e);
      throw e;
    }

    // Opened only after the whole document validated, so a bad config leaves no open journal.
    HashChainFileAuditSink auditJournal;
    try {
      auditJournal =
          new HashChainFileAuditSink(
              ctx.baseDir().resolve(auditFile), auditFsync, auditCheckpoints);
    } catch (IOException | RuntimeException e) {
      closeStateAfterFailedBuild(
          stateResource, new ConfigException("the audit journal could not be opened", e));
      throw e;
    }
    OtlpSpanExporter tracer = tracerFactory == null ? null : tracerFactory.get();
    AuditSink sink = auditJournal;
    for (AuditSink extra : extraSinks) {
      sink = tee(sink, extra);
    }
    if (ctx.extraAuditSink() != null) {
      sink = tee(sink, ctx.extraAuditSink());
    }

    if (!approvalFor.isEmpty()
        && (signingKey == null || (approverGroups.isEmpty() && approverGroupsBySource.isEmpty()))) {
      LOG.log(
          System.Logger.Level.WARNING,
          "approval is required for "
              + approvalFor
              + " but the signing key or approver groups are missing: those calls will be denied (fail-closed)");
    }

    CredentialProvider creds = ctx.credentialOverride();
    if (creds == null) {
      Map<String, StaticCredentialProvider.Spec> specs = new LinkedHashMap<>();
      for (SourceBuild sb : sources) {
        specs.put(sb.id, sb.credentials);
      }
      StaticCredentialProvider statics = new StaticCredentialProvider(specs);
      Map<String, TokenExchangeCredentials> exchanges = new LinkedHashMap<>();
      for (SourceBuild sb : sources) {
        if (sb.exchange != null) {
          exchanges.put(sb.id, sb.exchange);
        }
      }
      creds = exchanges.isEmpty() ? statics : new SourceCredentialProvider(statics, exchanges);
    }
    List<ToolSource> toolSources = new ArrayList<>();
    Map<String, SourceBuild> byId = new LinkedHashMap<>();
    for (SourceBuild sb : sources) {
      toolSources.add(sb.source);
      byId.put(sb.id, sb);
    }
    Consumer<Map<String, Object>> catalogEvents =
        e -> {
          Map<String, Object> rec = new LinkedHashMap<>(e);
          rec.put("ts", ctx.clock().instant().toString());
          rec.put("gateway", gatewayName);
          LOG.log(System.Logger.Level.INFO, "catalog: " + rec);
        };
    ToolCatalog catalog =
        new ToolCatalog(
            toolSources,
            (sourceId, st) -> byId.get(sourceId).bind(st),
            integrity,
            defScreen,
            failOnSourceError,
            acceptNew,
            catalogEvents);

    // Approval decisions go to the same hash-chained journal as the calls they authorise, so one
    // offline-verifiable file shows who asked, who approved, and what then ran.
    ApprovalService approvals =
        new ApprovalService(
            signingKey,
            state,
            approverGroups,
            approverGroupsBySource,
            Duration.ofSeconds(requestTtl),
            Duration.ofSeconds(tokenTtl),
            ctx.clock(),
            sink,
            gatewayName);
    approvals.promoteOnRetry(promoteOnRetry);
    approvals.quorum(quorum, quorumBySource);
    approvals.grants(grantSettings);
    if (notifyUrl != null) {
      DecisionMetrics notifyMetrics = metrics;
      approvals.notifier(
          new ApprovalWebhook(
              notifyUrl,
              notifyKey,
              notifyTimeout,
              new PinnedHttp(egressGuard::pin, notifyTimeout, null, egressProxy, reuseConnections),
              notifyMetrics == null ? null : notifyMetrics::approvalNotification,
              ctx.clock()));
      if (notifyConsoleUrl != null) {
        approvals.consoleUrl(notifyConsoleUrl);
      }
    }
    for (SourceBuild sb : sources) {
      int needed = approvals.largestQuorum(sb.id);
      if (needed > 1) {
        // Group membership lives in the identity provider, so it cannot be counted here.
        LOG.log(
            System.Logger.Level.WARNING,
            "source "
                + sb.id
                + " needs "
                + needed
                + " different approvers for some calls; make sure its approver groups hold at least"
                + " that many people besides any requester, or those calls can never be approved");
      }
    }
    VrpService vrp = new VrpService(signingKey, state, Duration.ofSeconds(vrpTtl), ctx.clock());
    GovernanceSettings settings =
        new GovernanceSettings(
            gatewayName,
            writeGroups,
            destructiveGroups,
            approvalFor,
            vrpEnabled,
            scopes,
            rate,
            valueBudget,
            argScreen,
            outputGuard,
            egressGuard,
            hooks,
            advertiseControls,
            auditArgs,
            listeners(metrics, tracer));
    GovernanceEngine engine =
        new GovernanceEngine(
            settings,
            catalog,
            pdp,
            approvals,
            vrp,
            state,
            sink,
            creds,
            breakers,
            ctx.clock(),
            checkArgumentUrls);
    engine.previewOnHold(previewOnHold);
    if (handleRetention > 0) {
      // P-8: optional AES-256 key (read early, above) so retained bodies are encrypted at rest.
      engine.enableResultHandles(
          new ResultHandleStore(
              state,
              ctx.clock(),
              Duration.ofSeconds(handleRetention),
              outputGuard.maxBytes(),
              handleEncryptionKey));
    }
    List<ContentGovernor.Binding> contentBindings = new ArrayList<>();
    for (SourceBuild sb : sources) {
      if (sb.content != null) {
        contentBindings.add(
            new ContentGovernor.Binding(
                sb.contentSource, sb.content, sb.discovery, sb.signedNames));
      }
    }
    ContentGovernor content =
        contentBindings.isEmpty()
            ? null
            : new ContentGovernor(
                settings,
                contentBindings,
                pdp,
                state,
                sink,
                creds,
                breakers,
                integrity,
                contentScreen,
                new ContentGovernor.Options(acceptNew, failOnSourceError, checkArgumentUrls),
                ctx.clock(),
                catalogEvents);
    try {
      catalog.load();
      valueBudget.validateAgainstCatalog(catalog);
      if (content != null) {
        content.load();
      }
    } catch (Exception e) {
      engine.close();
      if (tracer != null) {
        tracer.close();
      }
      closeStateAfterFailedBuild(stateResource, new ConfigException("gateway startup failed", e));
      throw e;
    }
    McpServerHandler handler =
        new McpServerHandler(
            engine,
            content,
            serverOptions,
            new SessionRegistry(ctx.clock(), sessionIdle, maxSessions));
    TokenRevocations revocations = new TokenRevocations(state, ctx.clock());
    // O-2 B: say at startup which write tools still hand raw backend text to the model.
    for (ToolCatalog.Entry e : catalog.entries()) {
      if (e.tool().toolClass() != ToolClass.READ
          && e.tool().outputPolicy().mode() == OutputPolicy.Mode.PASS_THROUGH) {
        LOG.log(
            System.Logger.Level.WARNING,
            "tool '"
                + e.tool().exposedName()
                + "' ("
                + e.tool().toolClass()
                + ") returns backend output PASS_THROUGH; set outputPolicy STRUCTURED_ALLOWLIST or HANDLE_ONLY"
                + " so a hostile result cannot steer the model after a write");
      }
    }
    AdminApi admin =
        new AdminApi(
                engine,
                content,
                approverGroups,
                auditVerifierGroups,
                () -> auditJournal.verify().ok(),
                serverOptions.allowedOrigins(),
                ctx.clock())
            .withRevocations(revokerGroups, revocations, Duration.ofSeconds(revocationRetention))
            .withResultRelease(resultReleaseGroups);
    ScheduledExecutorService refresher = null;
    if (refreshSeconds > 0) {
      refresher =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                Thread t = new Thread(r, "aegis-catalog-refresh");
                t.setDaemon(true);
                return t;
              });
      refresher.scheduleWithFixedDelay(
          () -> {
            try {
              catalog.refresh();
            } catch (Exception e) {
              LOG.log(System.Logger.Level.ERROR, "catalog refresh failed", e);
            }
            if (content != null) {
              try {
                content.refresh();
              } catch (Exception e) {
                LOG.log(System.Logger.Level.ERROR, "prompt catalog refresh failed", e);
              }
            }
          },
          refreshSeconds,
          refreshSeconds,
          TimeUnit.SECONDS);
    }
    return new Gateway(
        engine,
        handler,
        admin,
        hostSections,
        refresher,
        metrics,
        tracer,
        stateResource,
        ctx.env(),
        revocations,
        completeControl,
        durableState);
  }

  /**
   * {@code secrets: {source: env|file|vault|<provider>, settings: {...}}}. Absent or {@code env}
   * keeps the process environment. The Vault token itself always comes from the process environment
   * or a file, never from the provider it unlocks.
   */
  private static BuildContext secrets(
      ConfigNode s,
      Map<String, Object> raw,
      BuildContext ctx,
      List<ArtifactAdmission.Verified> pluginArtifacts,
      boolean completeControl)
      throws Exception {
    String source = s.string("source", "env").trim().toLowerCase(Locale.ROOT);
    ConfigNode settings = s.child("settings");
    Function<String, String> resolver;
    switch (source) {
      case "env" -> {
        return ctx;
      }
      case "file" ->
          resolver =
              new FileSecretProvider(ctx.baseDir().resolve(settings.requiredString("directory")));
      case "vault" -> {
        URI address = endpoint(settings, "address");
        EgressGuard vaultGuard = preliminaryEgress(raw, ctx);
        String why = vaultGuard.check(address);
        if (why != null) {
          throw settings.error("address", "is not allowed by config.egress: " + why);
        }
        String tokenEnv = settings.string("tokenEnv", null);
        String tokenFile = settings.string("tokenFile", null);
        if ((tokenEnv == null) == (tokenFile == null)) {
          throw new ConfigException(
              settings.path() + " needs exactly one of tokenEnv or tokenFile");
        }
        String token =
            tokenEnv != null
                ? requireEnv(ctx, tokenEnv, settings.path() + ".tokenEnv")
                : Files.readString(ctx.baseDir().resolve(tokenFile), StandardCharsets.UTF_8)
                    .strip();
        String ca = settings.string("caFile", null);
        VaultKvSecretProvider vault;
        try {
          vault =
              new VaultKvSecretProvider(
                  address,
                  settings.string("mount", "secret"),
                  settings.requiredString("path"),
                  token,
                  settings.string("namespace", null),
                  ca == null ? null : ctx.baseDir().resolve(ca),
                  Duration.ofMillis(settings.integer("timeoutMs", 5000)),
                  vaultGuard::pin);
        } catch (IOException e) {
          // Fail closed: no gateway starts without the secrets it was configured to read.
          throw new ConfigException(
              settings.path()
                  + ": could not read secrets from "
                  + address
                  + " ("
                  + e.getClass().getSimpleName()
                  + ")",
              e);
        }
        LOG.log(
            System.Logger.Level.INFO,
            "secrets: " + vault.names().size() + " keys read from " + address.getHost());
        resolver = vault;
      }
      default -> {
        SecretProviderFactory factory =
            provider(
                    SecretProviderFactory.class,
                    source,
                    SecretProviderFactory::type,
                    pluginArtifacts,
                    completeControl)
                .orElseThrow(
                    () ->
                        new ConfigException(
                            s.path()
                                + ".source unknown secret provider '"
                                + source
                                + "' (built in: env, file, vault; add a SecretProviderFactory provider jar for others)"));
        EgressGuard guard = preliminaryEgress(raw, ctx);
        resolver = factory.create(settings, ctx, guard::check);
        if (resolver == null) {
          throw new ConfigException(
              s.path() + ".source provider '" + source + "' produced no resolver");
        }
      }
    }
    return new BuildContext(
        resolver,
        ctx.baseDir(),
        ctx.clock(),
        ctx.resolver(),
        ctx.extraHooks(),
        ctx.extraAuditSink(),
        ctx.credentialOverride(),
        ctx.stateStore());
  }

  /**
   * The operator's own egress list (hosts, CIDRs, schemes; https by default) without source
   * endpoints: a secret store must be allowed explicitly, it is not implied by any source.
   */
  @SuppressWarnings("unchecked")
  private static EgressGuard preliminaryEgress(Map<String, Object> raw, BuildContext ctx) {
    Object e = raw.get("egress");
    ConfigNode egress =
        new ConfigNode("config.egress", e instanceof Map ? (Map<String, Object>) e : Map.of());
    Set<String> schemes = new LinkedHashSet<>(egress.strings("schemes"));
    if (schemes.isEmpty()) {
      schemes.add("https");
    }
    return new EgressGuard(
        egress.strings("allowHosts"), egress.strings("allowCidrs"), schemes, ctx.resolver());
  }

  /**
   * {@code access.approverGroupsBySource}: source id to a non-empty list of groups. An empty list
   * is refused, because it would read as "this source has its own approvers" while naming none.
   */
  private static Map<String, Set<String>> approverGroupsBySource(ConfigNode access) {
    Object raw = access.raw("approverGroupsBySource");
    if (raw == null) {
      return Map.of();
    }
    Map<String, Object> bySource = JsonValues.asObject(raw);
    if (bySource == null) {
      throw access.error(
          "approverGroupsBySource", "must be an object of source id to a list of groups");
    }
    Map<String, Set<String>> out = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : bySource.entrySet()) {
      String key = "approverGroupsBySource." + e.getKey();
      List<Object> listed = JsonValues.asList(e.getValue());
      if (listed == null || listed.isEmpty()) {
        throw access.error(key, "must be a non-empty list of groups");
      }
      Set<String> groups = new TreeSet<>();
      for (Object o : listed) {
        if (!(o instanceof String g) || g.isBlank()) {
          throw access.error(key, "must be a non-empty list of groups");
        }
        groups.add(g);
      }
      out.put(e.getKey(), groups);
    }
    return out;
  }

  private static void closeStateAfterFailedBuild(
      AutoCloseable stateResource, RuntimeException original) {
    if (stateResource == null) {
      return;
    }
    try {
      stateResource.close();
    } catch (Exception closeFailure) {
      original.addSuppressed(closeFailure);
    }
  }

  // ================================================================= sources

  /** Per-tool governance settings from configuration. */
  private record ToolSettings(
      ToolClass toolClass,
      List<ResourceRule> resources,
      String dryRunMode,
      String dryRunArgument,
      String previewTool,
      Set<String> allowedGroups,
      Set<String> actionScopes,
      long timeoutMillis,
      Map<String, Object> inputSchema,
      ExecutionContract executionContract,
      OutputPolicy outputPolicy) {}

  /** A verified signed document whose serial still has to be checked against the state store. */
  private record PendingSerial(String kind, long serial, String path) {}

  private static final class SourceBuild {
    String id;
    String namePrefix;
    ToolClass defaultClass;
    boolean hideUnlisted;

    /**
     * {@code strictProperties: true}: undeclared argument properties are refused whatever upstream
     * says.
     */
    boolean strictProperties;

    /** Fail startup unless every exposed tool has a non-free-form execution and output contract. */
    boolean completeControl;

    boolean quarantined;
    String evidence;

    /**
     * Exposed names pinned by this source's signed server-catalog record; null without a catalog.
     */
    Set<String> signedNames;

    long timeoutMillis;
    StaticCredentialProvider.Spec credentials;

    /**
     * Per-caller credentials by RFC 8693 exchange; null when the source uses a static credential.
     */
    TokenExchangeCredentials exchange;

    ToolSource source;
    List<URI> declaredEndpoints = new ArrayList<>();
    List<ArtifactAdmission.Verified> admittedArtifacts = List.of();
    String deploymentSubjectDigest;
    Map<String, ToolSettings> tools = new LinkedHashMap<>();
    Map<String, ToolExecutor> executorsByName = new LinkedHashMap<>();

    /** Input schemas of this source's tools where the gateway has them without a round trip. */
    Map<String, Map<String, Object>> schemasByName = new LinkedHashMap<>();

    ContentSettings content;
    ContentSource contentSource;
    Supplier<Map<String, String>> discovery;

    /** Filled on demand by {@link #executorsOfSource()}; see that method for why it is lazy. */
    private Map<String, ToolExecutor> sourceExecutors;

    /**
     * This source's own tools by name, for resolving a {@code dryRun.previewTool} on a source that
     * builds one executor per tool but does not fill {@link #executorsByName} while the config is
     * parsed (every source type except {@code http}).
     *
     * <p>Lazy, and consulted last, because for an {@code mcp} source discovery is a network round
     * trip: those sources dispatch by upstream name and are answered before this is ever reached.
     */
    Map<String, ToolExecutor> executorsOfSource() {
      if (sourceExecutors == null) {
        Map<String, ToolExecutor> found = new LinkedHashMap<>();
        try {
          for (ToolSource.SourcedTool st : source.discover()) {
            found.put(st.descriptor().name(), st.executor());
            if (st.descriptor().inputSchema() != null) {
              schemasByName.putIfAbsent(st.descriptor().name(), st.descriptor().inputSchema());
            }
          }
        } catch (Exception e) {
          throw new ConfigException(
              "source "
                  + id
                  + ": cannot list its tools to resolve a"
                  + " dryRun.previewTool: "
                  + e.getMessage(),
              e);
        }
        sourceExecutors = found;
      }
      return sourceExecutors;
    }

    /**
     * Resolves each resource lookup to the executor of the READ tool it names, with the rules a
     * {@code dryRun.previewTool} follows: another tool of this source, listed and explicitly READ.
     */
    private List<ResourceRule> withLookupExecutors(
        List<ResourceRule> rules, String upstream, ToolSource.SourcedTool st) {
      List<ResourceRule> out = new ArrayList<>();
      for (ResourceRule rule : rules) {
        ResourceRule.Lookup lookup = rule.lookup();
        if (lookup == null) {
          out.add(rule);
          continue;
        }
        String where =
            "source "
                + id
                + " tool "
                + upstream
                + ": resources lookup tool '"
                + lookup.tool()
                + "'";
        if (lookup.tool().equals(upstream)) {
          throw new ConfigException(where + " must be a different tool");
        }
        ToolSettings ls = tools.get(lookup.tool());
        if (ls == null || ls.toolClass() != ToolClass.READ) {
          throw new ConfigException(
              where
                  + " must be listed in this source's tools: section with class READ,"
                  + " because a lookup runs before the call is decided and must not change anything");
        }
        ToolExecutor executor = executorsByName.get(lookup.tool());
        if (executor == null && !st.executor().dispatchesByUpstreamName()) {
          executor = executorsOfSource().get(lookup.tool());
          if (executor == null) {
            throw new ConfigException(where + " is not a tool of this source");
          }
        }
        if (executor == null) {
          executor = st.executor();
        }
        // The lookup tool receives one argument and nothing else. Where its input schema is
        // known here, a name the tool does not take, or a tool that needs more than that one
        // value, would deny every call at run time; say so at startup instead.
        Map<String, Object> schema = schemasByName.get(lookup.tool());
        if (schema == null) {
          schema = ls.inputSchema();
        }
        if (schema != null) {
          Map<String, Object> props = JsonValues.object(schema, "properties");
          if (props != null && !props.containsKey(lookup.argument())) {
            throw new ConfigException(
                where
                    + ": lookup.argument '"
                    + lookup.argument()
                    + "' is not a property of that tool's input schema");
          }
          List<Object> needed = JsonValues.asList(schema.get("required"));
          if (needed != null) {
            for (Object name : needed) {
              if (!lookup.argument().equals(name)) {
                throw new ConfigException(
                    where
                        + " requires the argument '"
                        + name
                        + "', and a lookup sends only '"
                        + lookup.argument()
                        + "'");
              }
            }
          }
        }
        out.add(rule.withLookupExecutor(executor));
      }
      return out;
    }

    Optional<GovernedTool> bind(ToolSource.SourcedTool st) {
      if (quarantined) {
        // Source-wide quarantine is deliberately stronger than individual tool pinning: an
        // operator who has not accepted the source's evidence must not get a callable old tool
        // merely because it was discovered before the source was quarantined.
        return Optional.empty();
      }
      String upstream = st.descriptor().name();
      if (signedNames != null && !signedNames.contains(namePrefix + upstream)) {
        // The signed server record is this source's exact allow list: a tool it does not pin is
        // never bound, so no other pin (inline, manifest or another server's) can vouch for it.
        return Optional.empty();
      }
      ToolSettings s = tools.get(upstream);
      if (s == null && hideUnlisted) {
        return Optional.empty();
      }
      ToolClass cls = s != null && s.toolClass() != null ? s.toolClass() : defaultClass;
      // Upstream hints may only RAISE authority (0.1 overlays could downgrade DESTRUCTIVE to READ).
      Map<String, Object> ann = st.descriptor().annotations();
      if (ann != null
          && Boolean.TRUE.equals(ann.get("destructiveHint"))
          && !Boolean.TRUE.equals(ann.get("readOnlyHint"))) {
        cls = ToolClass.max(cls, ToolClass.DESTRUCTIVE);
      }
      DryRunSpec dry = DryRunSpec.GATEWAY;
      if (s != null && s.dryRunMode() != null) {
        switch (s.dryRunMode()) {
          case "GATEWAY" -> dry = DryRunSpec.GATEWAY;
          case "ARGUMENT" -> {
            // The preview flag must be something the backend actually receives and understands;
            // otherwise a "dry run" would be the real call with an ignored extra argument.
            Map<String, Object> props =
                JsonValues.object(st.descriptor().inputSchema(), "properties");
            if (props == null || !props.containsKey(s.dryRunArgument())) {
              throw new ConfigException(
                  "source "
                      + id
                      + " tool "
                      + upstream
                      + ": dryRun.argument '"
                      + s.dryRunArgument()
                      + "' is not a property of the tool's input schema");
            }
            dry = DryRunSpec.argument(s.dryRunArgument());
          }
          case "TOOL" -> {
            if (s.previewTool().equals(upstream)) {
              throw new ConfigException(
                  "source "
                      + id
                      + " tool "
                      + upstream
                      + ": dryRun.previewTool must be a different tool");
            }
            // A validate phase must not be able to change anything, or "dry run" is just the
            // operation under a friendlier name. So the preview tool has to be listed in this
            // source's tools: section and classified READ there, explicitly: relying on the
            // source default would make the guarantee depend on a value written elsewhere.
            ToolSettings ps = tools.get(s.previewTool());
            if (ps == null || ps.toolClass() == null) {
              throw new ConfigException(
                  "source "
                      + id
                      + " tool "
                      + upstream
                      + ": dryRun.previewTool '"
                      + s.previewTool()
                      + "' must be listed in this source's tools: section with an"
                      + " explicit class, because a preview has to be READ");
            }
            if (ps.toolClass() != ToolClass.READ) {
              throw new ConfigException(
                  "source "
                      + id
                      + " tool "
                      + upstream
                      + ": dryRun.previewTool '"
                      + s.previewTool()
                      + "' is "
                      + ps.toolClass()
                      + "; a preview must be classified READ"
                      + " so that validating cannot change anything");
            }
            // http sources: the preview tool's own executor, recorded while the config was
            // parsed. Sources that dispatch by upstream name (mcp, spark-connect) can reuse
            // their own executor, because the name in the ExecutionContext is what selects
            // the operation. Everything else resolves against the source's own tool list, so
            // the preview is genuinely the other tool's executor and never this one.
            ToolExecutor preview = executorsByName.get(s.previewTool());
            if (preview == null && !st.executor().dispatchesByUpstreamName()) {
              preview = executorsOfSource().get(s.previewTool());
              if (preview == null) {
                throw new ConfigException(
                    "source "
                        + id
                        + " tool "
                        + upstream
                        + ": dryRun.previewTool '"
                        + s.previewTool()
                        + "' is not a tool of this source");
              }
            }
            if (preview == null) {
              preview = st.executor();
            }
            dry = DryRunSpec.tool(preview, s.previewTool());
          }
          default -> throw new ConfigException("unknown dry-run mode " + s.dryRunMode());
        }
      }
      Map<String, Object> operatorSchema = s == null ? null : s.inputSchema();
      if (strictProperties) {
        // The server's schema may say additionalProperties: true, or say nothing. Either way, this
        // gateway forwards only the properties somebody declared (upstream or operator).
        operatorSchema =
            GovernedTool.strictProperties(st.descriptor().inputSchema(), operatorSchema);
      }
      ExecutionContract execution = s == null ? ExecutionContract.UNKNOWN : s.executionContract();
      OutputPolicy output = s == null ? OutputPolicy.PASS_THROUGH : s.outputPolicy();
      if (completeControl && !execution.allowedInCompleteControl()) {
        throw new ConfigException(
            "source "
                + id
                + " tool "
                + upstream
                + ": complete control refuses execution kind "
                + execution.kind()
                + "; configure a typed executionContract (FREE_FORM is never allowed)");
      }
      if (completeControl && !output.allowedInCompleteControl()) {
        throw new ConfigException(
            "source "
                + id
                + " tool "
                + upstream
                + ": complete control requires outputPolicy mode STRUCTURED_ALLOWLIST or HANDLE_ONLY");
      }
      return Optional.of(
          new GovernedTool(
              namePrefix + upstream,
              id,
              st.descriptor(),
              cls,
              s == null ? List.of() : withLookupExecutors(s.resources(), upstream, st),
              dry,
              s == null ? Set.of() : s.allowedGroups(),
              s == null ? Set.of() : s.actionScopes(),
              st.executor(),
              s != null && s.timeoutMillis() > 0 ? s.timeoutMillis() : timeoutMillis,
              operatorSchema,
              execution,
              output));
    }
  }

  /**
   * Reviewed external attestation bound by the host-anchored signed source block. Shape and
   * lifetime are always checked. When the host names {@link #REQUIRED_ATTESTATION_KEY} (always in
   * complete control) the attestation must also carry {@code signature}: an Ed25519 signature by
   * the deployment admission verifier over {@link #attestationStatement}, which binds the source
   * id, workload digest, evidence digest, verifier identity and expiry. The admission system
   * remains responsible for signing only after checking the actual image/workload digest.
   */
  private static String deploymentAttestation(
      ConfigNode source, BuildContext ctx, boolean completeControl, PublicKey attestationKey) {
    boolean present = source.has("deploymentAttestation");
    ConfigNode a = source.child("deploymentAttestation");
    if (!present) {
      return null;
    }
    String subject = a.requiredString("subjectDigest").toLowerCase(Locale.ROOT);
    String evidence = a.requiredString("evidenceDigest").toLowerCase(Locale.ROOT);
    String verifier = a.requiredString("verifier");
    String expiresText = a.requiredString("validUntil");
    if (!SHA256.matcher(subject).matches()) {
      throw a.error("subjectDigest", "must be sha256:<64 lower-case hex>");
    }
    if (!SHA256.matcher(evidence).matches()) {
      throw a.error("evidenceDigest", "must be sha256:<64 lower-case hex>");
    }
    if (!verifier.matches("[A-Za-z0-9][A-Za-z0-9._:/@-]{0,255}")) {
      throw a.error("verifier", "must be a 1..256 character identity");
    }
    Instant expires;
    try {
      expires = Instant.parse(expiresText);
    } catch (DateTimeParseException e) {
      throw a.error("validUntil", "must be an RFC 3339 instant");
    }
    if (!expires.isAfter(ctx.clock().instant())) {
      throw a.error("validUntil", "has expired at " + expires);
    }
    if (completeControl && expires.isAfter(ctx.clock().instant().plus(Duration.ofDays(30)))) {
      throw a.error("validUntil", "must be no more than 30 days ahead in complete control");
    }
    String signature = a.string("signature", null);
    if (attestationKey != null) {
      if (signature == null || signature.isBlank()) {
        throw a.error(
            "signature",
            "is required: " + REQUIRED_ATTESTATION_KEY + " names the admission verifier key");
      }
      byte[] statement =
          attestationStatement(
              source.requiredString("id"), subject, evidence, verifier, expiresText);
      try {
        if (!SignedCatalogManifest.verifySignature(statement, signature, attestationKey)) {
          throw a.error(
              "signature",
              "does not verify with the admission key named by " + REQUIRED_ATTESTATION_KEY);
        }
      } catch (IOException e) {
        throw a.error("signature", "could not be verified: " + e.getMessage());
      }
    }
    return subject;
  }

  /** The exact bytes a deployment admission verifier signs for one source. */
  public static byte[] attestationStatement(
      String sourceId,
      String subjectDigest,
      String evidenceDigest,
      String verifier,
      String validUntil) {
    return ("aegis-deployment-attestation-v1\n"
            + sourceId
            + "\n"
            + subjectDigest
            + "\n"
            + evidenceDigest
            + "\n"
            + verifier
            + "\n"
            + validUntil
            + "\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  /**
   * Every executable/script path in a complete-control stdio argv must be immutable and admitted.
   */
  private static void requireCommandArtifacts(
      ConfigNode source,
      List<String> command,
      List<String> prefix,
      Path workingDirectory,
      Path baseDir,
      List<ArtifactAdmission.Verified> admitted) {
    Set<Path> verified = new HashSet<>();
    for (ArtifactAdmission.Verified a : admitted) {
      verified.add(a.path());
    }
    if (!prefix.isEmpty()) {
      requireAdmittedPath(source, prefix.get(0), baseDir, verified, "sandbox launcher");
    }
    requireAdmittedPath(source, command.get(0), baseDir, verified, "server executable");
    // Remaining argv entries are required when they name a file that exists. Flags and ordinary
    // values are not paths; absolute paths are always treated as files and must resolve.
    List<String> tails = new ArrayList<>();
    if (prefix.size() > 1) {
      tails.addAll(prefix.subList(1, prefix.size()));
    }
    if (command.size() > 1) {
      tails.addAll(command.subList(1, command.size()));
    }
    Path argBase = workingDirectory == null ? baseDir : workingDirectory;
    for (String value : tails) {
      if (value.startsWith("-") || value.contains("=") || value.isBlank()) {
        continue;
      }
      Path raw;
      try {
        raw = Path.of(value);
      } catch (RuntimeException e) {
        continue;
      }
      Path candidate = raw.isAbsolute() ? raw.normalize() : argBase.resolve(raw).normalize();
      if (raw.isAbsolute() || Files.exists(candidate)) {
        requireAdmittedPath(source, value, argBase, verified, "script/data argv path");
      }
    }
  }

  private static void requireAdmittedPath(
      ConfigNode source, String value, Path baseDir, Set<Path> verified, String role) {
    Path raw;
    try {
      raw = Path.of(value);
    } catch (RuntimeException e) {
      throw source.error("command", role + " is not a valid path: " + value);
    }
    Path candidate = raw.isAbsolute() ? raw.normalize() : baseDir.resolve(raw).normalize();
    try {
      Path real = candidate.toRealPath(LinkOption.NOFOLLOW_LINKS);
      if (!verified.contains(real)) {
        throw source.error(
            "artifacts",
            "must include "
                + role
                + " "
                + candidate
                + " with its SHA-256 before complete-control stdio launch");
      }
    } catch (IOException e) {
      throw source.error(
          "command", "cannot resolve " + role + " " + candidate + " (" + e.getMessage() + ")");
    }
  }

  /**
   * The digest a signed server-catalog record pins for one {@code sources[]} block: the canonical
   * SHA-256 of the block as written (key order and number spelling do not matter). Any change to
   * the block, such as its URL, command, credentials reference, tool settings or trust state,
   * changes it.
   */
  public static String sourceDigest(Map<String, Object> sourceBlock) {
    return Digests.canonicalSha256(sourceBlock);
  }

  private static SourceBuild source(
      ConfigNode s, BuildContext ctx, boolean completeControl, PublicKey attestationKey)
      throws Exception {
    SourceBuild sb = new SourceBuild();
    sb.completeControl = completeControl;
    sb.id = s.requiredString("id");
    if (!ID.matcher(sb.id).matches()) {
      throw s.error("id", "must match " + ID.pattern());
    }
    String type = s.requiredString("type").toLowerCase(Locale.ROOT);
    // Verified before the source switch below, and therefore before stdio starts or a
    // ToolSourceFactory
    // provider is selected/initialized. The list and expected digests are bound by sourceDigest
    // when a
    // host-anchored signed server catalog is in force.
    sb.admittedArtifacts = ArtifactAdmission.verify(s, ctx.baseDir());
    sb.deploymentSubjectDigest = deploymentAttestation(s, ctx, completeControl, attestationKey);
    sb.namePrefix = s.string("namePrefix", "");
    sb.timeoutMillis = s.integer("timeoutMs", 30_000);
    // Only the two documented values are accepted: a typo must not silently fall back to EXPOSE.
    String unlisted = s.string("unlistedTools", "EXPOSE").trim().toUpperCase(Locale.ROOT);
    if (!"EXPOSE".equals(unlisted) && !"HIDE".equals(unlisted)) {
      throw s.error("unlistedTools", "must be EXPOSE or HIDE");
    }
    sb.hideUnlisted = "HIDE".equals(unlisted);
    sb.strictProperties = s.bool("strictProperties", false);
    if (completeControl && !sb.hideUnlisted) {
      throw s.error("unlistedTools", "must be HIDE when completeControl.enabled is true");
    }
    if (completeControl && !sb.strictProperties) {
      throw s.error("strictProperties", "must be true when completeControl.enabled is true");
    }
    try {
      sb.defaultClass = ToolClass.parse(s.string("defaultClass", "DESTRUCTIVE"));
    } catch (IllegalArgumentException e) {
      throw s.error("defaultClass", "must be READ, MUTATE or DESTRUCTIVE");
    }
    ConfigNode trust = s.child("trust");
    String trustState = trust.string("state", "ACTIVE").toUpperCase(Locale.ROOT);
    sb.evidence = trust.string("evidence", null);
    if (!"ACTIVE".equals(trustState) && !"QUARANTINED".equals(trustState)) {
      throw trust.error("state", "must be ACTIVE or QUARANTINED");
    }
    if ("QUARANTINED".equals(trustState) && (sb.evidence == null || sb.evidence.isBlank())) {
      throw trust.error("evidence", "is required when a source is QUARANTINED");
    }
    sb.quarantined = "QUARANTINED".equals(trustState);
    ConfigNode credentialNode = s.child("credentials");
    if ("token-exchange".equalsIgnoreCase(credentialNode.string("type", "none").trim())) {
      // Calls carry an exchanged per-caller token; discovery (tools/list) has no caller, so it uses
      // the separate discovery credential, which is the gateway's own.
      sb.exchange = tokenExchange(credentialNode, sb.id, ctx);
      sb.credentials = credentials(credentialNode.child("discovery"), ctx);
    } else {
      sb.credentials = credentials(credentialNode, ctx);
    }
    // Discovery (tools/list) uses the source's own service credentials, never a caller token.
    Supplier<Map<String, String>> discovery =
        () -> StaticCredentialProvider.headersFor(sb.credentials);
    switch (type) {
      case "mcp" -> {
        for (Map.Entry<String, ConfigNode> e : s.childMap("tools").entrySet()) {
          sb.tools.put(e.getKey(), toolSettings(e.getValue(), false));
        }
        String transport = s.string("transport", "http").toLowerCase(Locale.ROOT);
        HttpMcpClient.Era era = choice(s, "era", "AUTO", HttpMcpClient.Era.class);
        String legacyVersion = s.string("legacyVersion", null);
        int maxBytes = (int) s.integer("maxResponseBytes", 4 << 20);
        McpClient client;
        if ("http".equals(transport)) {
          URI url = endpoint(s, "url");
          sb.declaredEndpoints.add(url);
          if (completeControl && sb.deploymentSubjectDigest == null) {
            throw s.error(
                "deploymentAttestation", "is required for a remote MCP source in complete control");
          }
          // Pinned transport: discovery and calls connect only to addresses the egress control
          // approved in the same step (closes the DNS rebinding window of the JDK client).
          client =
              new HttpMcpClient(
                  url, era, legacyVersion, maxBytes, ctx.outbound(Duration.ofSeconds(5)));
        } else if ("stdio".equals(transport)) {
          List<String> cmd = s.strings("command");
          if (cmd.isEmpty()) {
            throw s.error("command", "is required for transport stdio");
          }
          Map<String, String> env = new LinkedHashMap<>();
          for (Map.Entry<String, String> e : s.stringMap("envFrom").entrySet()) {
            env.put(e.getKey(), requireEnv(ctx, e.getValue(), s.path() + ".envFrom." + e.getKey()));
          }
          env.putAll(s.stringMap("env"));
          String wd = s.string("workingDir", null);
          Path work = wd == null ? null : ctx.baseDir().resolve(wd).normalize();
          ConfigNode sandbox = s.child("sandbox");
          List<String> prefix = sandbox.strings("commandPrefix");
          ProcessLauncher launcher =
              prefix.isEmpty()
                  ? ProcessLauncher.direct()
                  : ProcessLauncher.prefixed(sandbox.requiredString("profile"), prefix);
          if (prefix.isEmpty()) {
            sandbox.string("profile", null); // consume and reject non-null below
            if (sandbox.has("profile")) {
              throw sandbox.error("profile", "requires commandPrefix");
            }
          }
          if (completeControl && !launcher.sandboxed()) {
            throw sandbox.error(
                "commandPrefix", "is required when completeControl.enabled is true");
          }
          if (completeControl) {
            requireCommandArtifacts(s, cmd, prefix, work, ctx.baseDir(), sb.admittedArtifacts);
          }
          client =
              new StdioMcpClient(
                  cmd, env, work, era, legacyVersion, maxBytes, launcher, completeControl);
        } else {
          throw s.error("transport", "must be http or stdio");
        }
        sb.source = new McpProxyToolSource(sb.id, client, discovery, sb.timeoutMillis);
        sb.content = contentSettings(s, sb);
        if (sb.content != null) {
          sb.contentSource = new McpContentSource(sb.id, client);
          sb.discovery = discovery;
        }
      }
      case "http" -> {
        URI baseUrl = endpoint(s, "baseUrl");
        sb.declaredEndpoints.add(baseUrl);
        if (completeControl && sb.deploymentSubjectDigest == null) {
          throw s.error(
              "deploymentAttestation", "is required for a remote HTTP source in complete control");
        }
        OutboundHttp http = ctx.outbound(Duration.ofSeconds(5));
        List<ToolSource.SourcedTool> tools = new ArrayList<>();
        Map<String, String> templates = new LinkedHashMap<>();
        for (ConfigNode t : s.children("tools")) {
          String name = t.requiredString("name");
          if (sb.tools.containsKey(name)) {
            throw t.error("name", "duplicate tool '" + name + "'");
          }
          Object schemaRaw = t.raw("inputSchema");
          Map<String, Object> schema =
              schemaRaw == null ? Map.of("type", "object") : JsonValues.asObject(schemaRaw);
          if (schema == null) {
            throw t.error("inputSchema", "must be an object");
          }
          ToolDescriptor d =
              new ToolDescriptor(
                  name,
                  t.string("title", null),
                  t.requiredString("description"),
                  schema,
                  JsonValues.asObject(t.raw("outputSchema")),
                  null);
          ConfigNode req = t.child("request");
          String path = req.string("path", "");
          List<Object> required = JsonValues.asList(schema.get("required"));
          for (String ph : HttpToolExecutor.pathPlaceholders(path)) {
            if (required == null || !required.contains(ph)) {
              throw req.error(
                  "path", "placeholder {" + ph + "} must be listed in inputSchema.required");
            }
          }
          ConfigNode resp = t.child("response");
          String pointer = resp.string("pointer", null);
          HttpToolSpec.ResponseStatusCheck statusCheck = null;
          if (resp.has("status")) {
            ConfigNode statusCheckNode = resp.child("status");
            String statusPointer = statusCheckNode.requiredString("pointer");
            if (!statusCheckNode.has("equals")) {
              throw statusCheckNode.error("equals", "is required");
            }
            statusCheck =
                new HttpToolSpec.ResponseStatusCheck(
                    JsonPointer.parse(statusPointer), statusCheckNode.integer("equals", 0));
          }
          HttpToolSpec spec =
              new HttpToolSpec(
                  req.string("method", "GET").toUpperCase(Locale.ROOT),
                  path,
                  req.stringMap("query"),
                  req.raw("body"),
                  req.stringMap("headers"),
                  pointer == null ? null : JsonPointer.parse(pointer),
                  statusCheck,
                  (int) resp.integer("maxBytes", 1 << 20));
          HttpToolExecutor exec = HttpToolExecutor.over(baseUrl, spec, http);
          String bodyText = spec.body() == null ? "" : Json.write(spec.body());
          templates.put(
              name,
              path
                  + " "
                  + String.join(" ", spec.query().values())
                  + " "
                  + (bodyText.contains("{*}") ? "{" + "*ALL*" + "}" : bodyText));
          ToolSettings ts = toolSettings(t, true);
          sb.tools.put(name, ts);
          sb.executorsByName.put(name, exec);
          sb.schemasByName.put(name, schema);
          tools.add(new ToolSource.SourcedTool(d, exec));
        }
        if (tools.isEmpty()) {
          throw s.error("tools", "must declare at least one tool for an http source");
        }
        for (Map.Entry<String, ToolSettings> te : sb.tools.entrySet()) {
          ToolSettings ts = te.getValue();
          if ("TOOL".equals(ts.dryRunMode()) && !sb.executorsByName.containsKey(ts.previewTool())) {
            throw s.error(
                "tools",
                "dryRun.previewTool '" + ts.previewTool() + "' is not a tool of this source");
          }
          String tpl = templates.get(te.getKey());
          if ("ARGUMENT".equals(ts.dryRunMode())
              && !tpl.contains("{" + ts.dryRunArgument() + "}")
              && !tpl.contains("{*ALL*}")) {
            throw s.error(
                "tools",
                "tool "
                    + te.getKey()
                    + ": dryRun.argument '"
                    + ts.dryRunArgument()
                    + "' is not referenced by the request template, so the backend would never see it");
          }
        }
        sb.source = new HttpToolSource(sb.id, tools);
      }
      default -> {
        if (completeControl && sb.admittedArtifacts.isEmpty()) {
          throw s.error(
              "artifacts",
              "must verify the source plugin JAR(s) before loading a plugin in complete control");
        }
        for (Map.Entry<String, ConfigNode> e : s.childMap("tools").entrySet()) {
          sb.tools.put(e.getKey(), toolSettings(e.getValue(), false));
        }
        ToolSourceFactory f =
            provider(
                    ToolSourceFactory.class,
                    type,
                    ToolSourceFactory::type,
                    sb.admittedArtifacts,
                    completeControl)
                .orElseThrow(
                    () ->
                        new ConfigException(
                            s.path()
                                + ".type unknown or unadmitted source type '"
                                + type
                                + "' (built-in: mcp, http; others need an admitted ToolSourceFactory on the classpath)"));
        sb.source = f.create(sb.id, s.child("settings"), ctx);
        // A plugin's configured endpoints join egress the way an http source's baseUrl does.
        List<URI> pluginEndpoints = sb.source.configuredEndpoints();
        for (URI u : pluginEndpoints == null ? List.<URI>of() : pluginEndpoints) {
          if (u == null
              || u.getScheme() == null
              || u.getHost() == null
              || u.getHost().isEmpty()
              || u.getRawUserInfo() != null) {
            sb.source.close();
            throw new ConfigException(
                s.path()
                    + ".settings: source type '"
                    + type
                    + "' reported an endpoint that is not scheme://host[:port] without user-info");
          }
          sb.declaredEndpoints.add(u);
        }
      }
    }
    if (completeControl && !sb.declaredEndpoints.isEmpty() && sb.deploymentSubjectDigest == null) {
      try {
        sb.source.close();
      } catch (Exception ignored) {
        // source was never admitted; retain the configuration error
      }
      throw s.error(
          "deploymentAttestation", "is required for every remote endpoint in complete control");
    }
    return sb;
  }

  /**
   * Resources, prompts and completion of an mcp source. Absent sections mean OFF, so an existing
   * MCP server's resources and prompts are never exposed unless the operator opts in.
   */
  private static ContentSettings contentSettings(ConfigNode s, SourceBuild sb) {
    boolean resources = s.has("resources");
    boolean prompts = s.has("prompts");
    boolean completions = s.bool("completions", false);
    if (!resources && !prompts) {
      if (completions) {
        throw s.error("completions", "needs a resources or prompts section on the same source");
      }
      return null;
    }
    ConfigNode r = s.child("resources");
    ConfigNode p = s.child("prompts");
    List<String> uriPatterns = r.strings("uriPatterns");
    if (resources && uriPatterns.isEmpty()) {
      throw r.error(
          "uriPatterns",
          "must list at least one resource URI glob (for example \"file:///data/*\")");
    }
    for (String u : uriPatterns) {
      if (u.isBlank() || "*".equals(u.trim())) {
        throw r.error(
            "uriPatterns",
            "must be specific URI globs; \"*\" would expose every resource of the server");
      }
    }
    return new ContentSettings(
        sb.id,
        sb.namePrefix,
        resources,
        uriPatterns,
        r.stringSet("allowedGroups"),
        r.bool("allowBinary", false),
        prompts,
        p.strings("names"),
        p.stringSet("allowedGroups"),
        p.bool("allowBinary", false),
        completions,
        sb.timeoutMillis);
  }

  private static ToolSettings toolSettings(ConfigNode t, boolean classRequired) {
    String cls = classRequired ? t.requiredString("class") : t.string("class", null);
    List<ResourceRule> res = new ArrayList<>();
    for (ConfigNode r : t.children("resources")) {
      List<JsonPointer> ptrs = new ArrayList<>();
      if (r.has("pointer")) {
        ptrs.add(JsonPointer.parse(r.requiredString("pointer")));
      }
      for (String p : r.strings("pointers")) {
        ptrs.add(JsonPointer.parse(p));
      }
      ResourceRule.Lookup lookup = null;
      if (r.has("lookup")) {
        // A second resource read from the backend: a stable attribute of what the call names by
        // id. The tool is resolved to its executor when the source is bound.
        ConfigNode lk = r.child("lookup");
        try {
          lookup =
              new ResourceRule.Lookup(
                  lk.requiredString("type"),
                  lk.requiredString("tool"),
                  JsonPointer.parse(lk.requiredString("pointer")),
                  // The lookup tool's argument that receives the value. Unset: the name the call
                  // used, the last segment of this rule's pointer.
                  lk.string("argument", null),
                  null);
        } catch (IllegalArgumentException e) {
          throw new ConfigException(lk.path() + ": " + e.getMessage());
        }
        if (lookup.type().equals(r.requiredString("type"))) {
          throw lk.error("type", "must differ from the type of the resource it is looked up for");
        }
      }
      try {
        res.add(
            new ResourceRule(
                r.requiredString("type"),
                ptrs,
                r.string("join", "."),
                r.bool("required", true),
                lookup));
      } catch (IllegalArgumentException e) {
        throw new ConfigException(r.path() + ": " + e.getMessage());
      }
    }
    ConfigNode dry = t.child("dryRun");
    String mode = dry.has("mode") ? dry.requiredString("mode").toUpperCase(Locale.ROOT) : null;
    String arg = dry.string("argument", null);
    String preview = dry.string("previewTool", null);
    if ("ARGUMENT".equals(mode) && arg == null) {
      throw dry.error("argument", "is required for mode ARGUMENT");
    }
    if ("TOOL".equals(mode) && preview == null) {
      throw dry.error("previewTool", "is required for mode TOOL");
    }
    Set<String> actionScopes = actionScopes(t);
    // For a proxied (mcp) tool this is the OPERATOR's schema, checked in addition to the one the
    // server
    // published. It is the way to forbid properties a server's open schema would let through.
    // (For an http source the configured inputSchema IS the tool definition, read by the caller;
    // there is
    // no separate upstream schema to overlay, so it is not repeated here.)
    Map<String, Object> operatorSchema = null;
    Object schemaRaw = classRequired ? null : t.raw("inputSchema");
    if (schemaRaw != null) {
      operatorSchema = JsonValues.asObject(schemaRaw);
      if (operatorSchema == null) {
        throw t.error("inputSchema", "must be an object");
      }
      String bad = SchemaValidator.validate(operatorSchema, Map.of());
      if (bad != null && !bad.startsWith("missing required property")) {
        throw t.error("inputSchema", "is not a usable schema: " + bad);
      }
    }
    ExecutionContract execution;
    ConfigNode executionNode = t.child("executionContract");
    try {
      ExecutionContract.Kind kind =
          ExecutionContract.Kind.valueOf(
              executionNode.string("kind", "UNKNOWN").trim().toUpperCase(Locale.ROOT));
      execution = new ExecutionContract(kind, executionNode.string("operationId", null));
    } catch (IllegalArgumentException e) {
      throw executionNode.error("kind", e.getMessage());
    }
    OutputPolicy outputPolicy;
    ConfigNode outputNode = t.child("outputPolicy");
    try {
      OutputPolicy.Mode outputMode =
          OutputPolicy.Mode.valueOf(
              outputNode.string("mode", "PASS_THROUGH").trim().toUpperCase(Locale.ROOT));
      Object outputSchemaRaw = outputNode.raw("schema");
      Map<String, Object> outputSchema =
          outputSchemaRaw == null ? null : JsonValues.asObject(outputSchemaRaw);
      if (outputSchemaRaw != null && outputSchema == null) {
        throw outputNode.error("schema", "must be an object");
      }
      outputPolicy = new OutputPolicy(outputMode, outputSchema);
    } catch (ConfigException e) {
      throw e;
    } catch (IllegalArgumentException e) {
      throw outputNode.error("mode", e.getMessage());
    }
    return new ToolSettings(
        cls == null ? null : ToolClass.parse(cls),
        res,
        mode,
        arg,
        preview,
        t.stringSet("allowedGroups"),
        actionScopes,
        t.integer("timeoutMs", 0),
        operatorSchema,
        execution,
        outputPolicy);
  }

  /** Exact RFC 6749 scope tokens, configured by the operator for one governed tool action. */
  private static Set<String> actionScopes(ConfigNode t) {
    Set<String> scopes = new TreeSet<>(t.strings("actionScopes"));
    for (String scope : scopes) {
      if (!ACTION_SCOPE.matcher(scope).matches()) {
        throw t.error(
            "actionScopes",
            "must contain RFC 6749 scope tokens (printable ASCII without space, quote or backslash)");
      }
    }
    return Set.copyOf(scopes);
  }

  /**
   * {@code credentials: {type: token-exchange, tokenEndpoint, clientIdEnv, clientSecretEnv,
   * audience, resource, scope, timeoutMs, checkSubject, discovery: {...static credential...}}}.
   */
  private static TokenExchangeCredentials tokenExchange(
      ConfigNode c, String sourceId, BuildContext ctx) {
    URI endpoint = endpoint(c, "tokenEndpoint");
    String audience = c.string("audience", null);
    String resource = c.string("resource", null);
    if (audience == null && resource == null) {
      throw c.error(
          "audience",
          "or resource is required: an exchanged token must be limited to this backend");
    }
    long timeout = c.integer("timeoutMs", 5000);
    if (timeout < 100 || timeout > 60_000) {
      throw c.error("timeoutMs", "must be between 100 and 60000");
    }
    return new TokenExchangeCredentials(
        sourceId,
        new TokenExchangeCredentials.Settings(
            endpoint,
            requireEnv(ctx, c.requiredString("clientIdEnv"), c.path() + ".clientIdEnv"),
            requireEnv(ctx, c.requiredString("clientSecretEnv"), c.path() + ".clientSecretEnv"),
            audience,
            resource,
            c.string("scope", null),
            Duration.ofMillis(timeout),
            c.bool("checkSubject", true)),
        ctx.clock(),
        ctx.outbound(Duration.ofMillis(timeout)));
  }

  private static StaticCredentialProvider.Spec credentials(ConfigNode c, BuildContext ctx) {
    StaticCredentialProvider.Kind kind =
        choice(c, "type", "none", StaticCredentialProvider.Kind.class);
    return switch (kind) {
      case NONE -> new StaticCredentialProvider.Spec(kind, null, null, null, null);
      case BEARER ->
          new StaticCredentialProvider.Spec(
              kind,
              null,
              requireEnv(ctx, c.requiredString("tokenEnv"), c.path() + ".tokenEnv"),
              null,
              null);
      case BASIC ->
          new StaticCredentialProvider.Spec(
              kind,
              null,
              null,
              requireEnv(ctx, c.requiredString("usernameEnv"), c.path() + ".usernameEnv"),
              requireEnv(ctx, c.requiredString("passwordEnv"), c.path() + ".passwordEnv"));
      case HEADER ->
          new StaticCredentialProvider.Spec(
              kind,
              c.requiredString("header"),
              requireEnv(ctx, c.requiredString("valueEnv"), c.path() + ".valueEnv"),
              null,
              null);
    };
  }

  private static URI endpoint(ConfigNode s, String key) {
    URI u;
    try {
      u = URI.create(s.requiredString(key));
    } catch (IllegalArgumentException e) {
      throw s.error(key, "is not a valid URL");
    }
    String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (!("http".equals(scheme) || "https".equals(scheme))
        || u.getHost() == null
        || u.getRawUserInfo() != null) {
      throw s.error(key, "must be an absolute http(s) URL without user-info");
    }
    return u;
  }

  /** {@code approval.quorum}: tool class to the number of different approvers it needs. */
  private static Map<ToolClass, Integer> quorum(
      ConfigNode approval, String key, Object raw, Set<ToolClass> approvalFor) {
    if (raw == null) {
      return Map.of();
    }
    Map<String, Object> byClass = JsonValues.asObject(raw);
    if (byClass == null) {
      throw approval.error(key, "must be an object of tool class to a number of approvers");
    }
    Map<ToolClass, Integer> out = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : byClass.entrySet()) {
      ToolClass cls;
      try {
        cls = ToolClass.parse(e.getKey());
      } catch (IllegalArgumentException ex) {
        throw approval.error(key + "." + e.getKey(), "is not a tool class");
      }
      if (!approvalFor.contains(cls)) {
        throw approval.error(
            key + "." + e.getKey(), "names a class that approval.requiredFor does not cover");
      }
      Long n = JsonValues.integral(e.getValue());
      if (n == null || n < 1 || n > ApprovalService.MAX_QUORUM) {
        throw approval.error(
            key + "." + e.getKey(), "must be between 1 and " + ApprovalService.MAX_QUORUM);
      }
      out.put(cls, n.intValue());
    }
    return out;
  }

  private static byte[] signingKey(ConfigNode approval, BuildContext ctx) throws Exception {
    String env = approval.string("keyEnv", null);
    String file = approval.string("keyFile", null);
    String value = null;
    if (env != null) {
      value = ctx.env().apply(env);
      if (value == null) {
        throw approval.error("keyEnv", "names " + env + ", which is not set by secrets.source");
      }
    } else if (file != null) {
      value = Files.readString(ctx.baseDir().resolve(file), StandardCharsets.UTF_8).trim();
    }
    if (value == null) {
      return null;
    }
    byte[] key = value.getBytes(StandardCharsets.UTF_8);
    if (key.length < 32) {
      throw approval.error(env != null ? "keyEnv" : "keyFile", "key must be at least 32 bytes");
    }
    return key;
  }

  /**
   * Builds the built-in {@code remote} hook. The endpoint is checked against the egress allow list
   * here, at startup, and refused if it is not allowed, so an operator is told at once that a
   * control they configured would send governance data somewhere the egress policy does not permit.
   * Every later call also goes through {@link PinnedHttp}: the host is re-checked and the socket
   * connects only to the checked answers.
   */
  private static GovernanceHook remoteHook(
      BuildContext ctx,
      ConfigNode s,
      EgressGuard egressGuard,
      PinnedHttp.Proxy proxy,
      boolean reuseConnections) {
    URI url;
    try {
      url = new URI(s.requiredString("url"));
    } catch (URISyntaxException e) {
      throw s.error("url", "must be a URI");
    }
    String why = egressGuard.check(url);
    if (why != null) {
      throw s.error("url", "is not allowed by config.egress: " + why);
    }
    Map<String, String> headers = new LinkedHashMap<>();
    String tokenEnv = s.string("tokenEnv", null);
    if (tokenEnv != null) {
      headers.put("Authorization", "Bearer " + requireEnv(ctx, tokenEnv, s.path() + ".tokenEnv"));
    }
    Set<RemoteHook.Phase> phases = EnumSet.noneOf(RemoteHook.Phase.class);
    for (String p : s.strings("phases")) {
      try {
        phases.add(RemoteHook.Phase.valueOf(p.trim().toUpperCase(Locale.ROOT)));
      } catch (IllegalArgumentException e) {
        throw s.error("phases", "must name BEFORE and/or AFTER");
      }
    }
    return new RemoteHook(
        s.string("name", "remote"),
        url,
        Duration.ofMillis(s.integer("timeoutMs", 2000)),
        headers,
        s.bool("includeArguments", false),
        s.bool("includeResult", false),
        (int) s.integer("maxResponseBytes", 8192),
        phases,
        new PinnedHttp(
            egressGuard::pin,
            Duration.ofMillis(s.integer("timeoutMs", 2000)),
            null,
            proxy,
            reuseConnections));
  }

  /**
   * The observers, in order. Both are optional and both are read-only: neither can change a
   * decision.
   */
  private static List<DecisionListener> listeners(
      DecisionMetrics metrics, OtlpSpanExporter tracer) {
    List<DecisionListener> out = new ArrayList<>();
    if (metrics != null) {
      out.add(metrics);
    }
    if (tracer != null) {
      out.add(tracer);
    }
    return out;
  }

  /**
   * Builds the built-in {@code sql-readonly} hook. The argument names are required rather than
   * defaulted: a guard that silently checks nothing reads like protection and is worse than no
   * guard.
   */
  private static GovernanceHook sqlReadOnlyHook(ConfigNode s) {
    List<String> args = s.strings("arguments");
    if (args.isEmpty()) {
      throw s.error(
          "arguments", "must name at least one statement argument to check, for example [sql]");
    }
    // functions: DENY_LISTED (default) refuses the known side-effecting functions; DENY_UNLISTED
    // refuses
    // every function call that is not on the allow list (built-in read-only functions plus
    // allowFunctions).
    String functions = s.string("functions", "DENY_LISTED").trim().toUpperCase(Locale.ROOT);
    Set<String> allowed = null;
    if ("DENY_UNLISTED".equals(functions)) {
      allowed = new LinkedHashSet<>();
      if (s.bool("useDefaultAllowedFunctions", true)) {
        allowed.addAll(SqlReadOnlyHook.DEFAULT_ALLOWED_FUNCTIONS);
      }
      allowed.addAll(s.strings("allowFunctions"));
    } else if (!"DENY_LISTED".equals(functions)) {
      throw s.error("functions", "must be DENY_LISTED or DENY_UNLISTED");
    } else if (s.has("allowFunctions") || s.has("useDefaultAllowedFunctions")) {
      throw s.error("allowFunctions", "only applies with functions: DENY_UNLISTED");
    }
    return new SqlReadOnlyHook(
        s.string("name", "sql-readonly"),
        new LinkedHashSet<>(args),
        (int) s.integer("maxChars", 8192),
        allowed);
  }

  /**
   * Host-level setting naming the review public key (an X.509 PEM file). When set, the gateway
   * starts only with a {@code serverCatalog} verified by that exact key. It is read from the host's
   * environment (or the JVM system property {@code aegis.requireServerCatalogKey}), never from the
   * configuration file, so editing the configuration cannot drop the catalog or replace its key.
   */
  public static final String REQUIRED_CATALOG_KEY = "AEGIS_REQUIRE_SERVER_CATALOG_KEY";

  /**
   * Host-level setting naming the deployment admission verifier's Ed25519 public key (X.509 PEM,
   * absolute path). When set (required in complete control) every deploymentAttestation must carry
   * a signature by that key. JVM property alternative: {@code aegis.requireAttestationKey}.
   */
  public static final String REQUIRED_ATTESTATION_KEY = "AEGIS_REQUIRE_ATTESTATION_KEY";

  private static PublicKey requiredAttestationKey(BuildContext host) {
    String v = host.env().apply(REQUIRED_ATTESTATION_KEY);
    if (v == null || v.isBlank()) {
      v = System.getProperty("aegis.requireAttestationKey");
    }
    if (v == null || v.isBlank()) {
      return null;
    }
    Path p = Path.of(v.strip());
    if (!p.isAbsolute()) {
      throw new ConfigException(
          REQUIRED_ATTESTATION_KEY + " must be an absolute path to the admission public key");
    }
    try {
      return SignedCatalogManifest.readPublicKey(p);
    } catch (IOException e) {
      throw new ConfigException(
          REQUIRED_ATTESTATION_KEY + ": cannot read the admission public key: " + e.getMessage(),
          e);
    }
  }

  /**
   * Host-level setting holding the SHA-256 of the {@code completeControl.artifacts} list (the
   * plugin allow list), computed by {@link #sourceDigest} over {@code {"artifacts": [...]}}.
   * Required whenever that list is non-empty: someone who can edit the configuration and write to
   * the classpath must not be able to admit a new plugin without the host operator re-anchoring the
   * digest (O-4 B). JVM property alternative: {@code aegis.requirePluginDigest}.
   */
  public static final String REQUIRED_PLUGIN_DIGEST = "AEGIS_REQUIRE_PLUGIN_DIGEST";

  /**
   * {@code approval.notify.consoleUrl}: absolute http(s) base of the reference approver console. No
   * userinfo (credentials), no fragment (the gateway appends {@code #request=...}), and no query
   * string. Not checked against egress: the link is for humans and mail/chat clients, not for an
   * outbound call from the gateway.
   */
  private static String parseNotifyConsoleUrl(ConfigNode notifyNode) {
    String raw = notifyNode.requiredString("consoleUrl").strip();
    URI uri;
    try {
      uri = new URI(raw);
    } catch (URISyntaxException e) {
      throw notifyNode.error("consoleUrl", "must be a URI");
    }
    if (uri.getScheme() == null
        || (!"https".equals(uri.getScheme()) && !"http".equals(uri.getScheme()))) {
      throw notifyNode.error("consoleUrl", "must be an http or https URL");
    }
    if (uri.getRawUserInfo() != null) {
      throw notifyNode.error("consoleUrl", "must not carry a user or password");
    }
    if (uri.getHost() == null || uri.getHost().isBlank()) {
      throw notifyNode.error("consoleUrl", "must name a host");
    }
    if (uri.getRawFragment() != null) {
      throw notifyNode.error("consoleUrl", "must not carry a fragment; the gateway adds #request=");
    }
    if (uri.getRawQuery() != null) {
      throw notifyNode.error("consoleUrl", "must not carry a query string");
    }
    return uri.toString();
  }

  /** Decodes a 32-byte AES-256 key from 64 hex characters or base64 (standard or URL). */
  private static byte[] decodeAes256(String value, ConfigNode where) {
    String v = value.strip();
    byte[] key;
    if (v.matches("[0-9a-fA-F]{64}")) {
      key = HexFormat.of().parseHex(v);
    } else {
      try {
        key =
            (v.indexOf('-') >= 0 || v.indexOf('_') >= 0)
                ? Base64.getUrlDecoder().decode(v)
                : Base64.getDecoder().decode(v);
      } catch (IllegalArgumentException e) {
        throw where.error(
            "handleEncryptionKeyEnv",
            "must be 64 hex characters or base64 for a 32-byte AES-256 key");
      }
    }
    if (key.length != 32) {
      throw where.error(
          "handleEncryptionKeyEnv", "must decode to exactly 32 bytes (AES-256); got " + key.length);
    }
    return key;
  }

  private static void requirePluginDigest(ConfigNode completeControlNode, BuildContext host) {
    List<Object> artifacts = JsonValues.asList(completeControlNode.raw("artifacts"));
    if (artifacts == null || artifacts.isEmpty()) {
      return;
    }
    String v = host.env().apply(REQUIRED_PLUGIN_DIGEST);
    if (v == null || v.isBlank()) {
      v = System.getProperty("aegis.requirePluginDigest");
    }
    if (v == null || v.isBlank()) {
      throw completeControlNode.error(
          "artifacts",
          "lists plugin JARs, so host-side "
              + REQUIRED_PLUGIN_DIGEST
              + " must hold the digest of this list (configuration alone must not be able to admit a plugin)");
    }
    String actual = sourceDigest(Map.of("artifacts", artifacts));
    String expected = v.strip().toLowerCase(Locale.ROOT);
    if (!expected.startsWith("sha256:")) {
      expected = "sha256:" + expected;
    }
    if (!MessageDigest.isEqual(
        actual.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
      throw completeControlNode.error(
          "artifacts",
          "differs from the plugin list anchored by "
              + REQUIRED_PLUGIN_DIGEST
              + " (this list is "
              + actual
              + ")");
    }
  }

  /** JVM system property alternative to {@link #REQUIRED_CATALOG_KEY}, for hosts such as Knox. */
  public static final String REQUIRED_CATALOG_KEY_PROPERTY = "aegis.requireServerCatalogKey";

  private static Path requiredCatalogKey(BuildContext host) {
    String v = host.env().apply(REQUIRED_CATALOG_KEY);
    if (v == null || v.isBlank()) {
      v = System.getProperty(REQUIRED_CATALOG_KEY_PROPERTY);
    }
    if (v == null || v.isBlank()) {
      return null;
    }
    Path p = Path.of(v.strip());
    if (!p.isAbsolute()) {
      // A relative path would resolve against whatever directory the configuration lives in.
      throw new ConfigException(
          REQUIRED_CATALOG_KEY + " must be an absolute path to the review public key");
    }
    return p;
  }

  private static String requireEnv(BuildContext ctx, String name, String where) {
    String v = ctx.env().apply(name);
    if (v == null || v.isEmpty()) {
      throw new ConfigException(where + " names " + name + ", which is not set by secrets.source");
    }
    return v;
  }

  /**
   * Reads an enumerated value. An unknown value stops startup with the key path and the accepted
   * values, rather than surfacing as a bare {@link IllegalArgumentException} without context.
   */
  private static <E extends Enum<E>> E choice(ConfigNode n, String key, String def, Class<E> type) {
    String v = n.string(key, def);
    try {
      return Enum.valueOf(type, v.trim().toUpperCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      List<String> names = new ArrayList<>();
      for (E c : type.getEnumConstants()) {
        names.add(c.name());
      }
      throw n.error(key, "must be one of " + names);
    }
  }

  private static ControlMode controlMode(ConfigNode n, String key) {
    try {
      return ControlMode.parse(n.string(key, "ENFORCE"));
    } catch (IllegalArgumentException e) {
      throw n.error(key, "must be ENFORCE, AUDIT or OFF");
    }
  }

  private static Set<ToolClass> classes(List<String> names, ConfigNode where) {
    Set<ToolClass> out = EnumSet.noneOf(ToolClass.class);
    for (String n : names) {
      try {
        out.add(ToolClass.parse(n));
      } catch (IllegalArgumentException e) {
        throw new ConfigException(where.path() + ": " + e.getMessage());
      }
    }
    return out;
  }

  /**
   * Finds a plugin by type. A provider whose own dependencies are missing (for example the Kafka
   * admin source without kafka-clients) is skipped with a warning instead of breaking every other
   * source; it only matters if configuration actually asks for that type.
   */
  private static <T> Optional<T> provider(Class<T> spi, String type, Function<T, String> typeOf) {
    return provider(spi, type, typeOf, List.of(), false);
  }

  /**
   * As {@link #provider(Class, String, java.util.function.Function)}, but in complete-control mode
   * a provider class is instantiated only when its actual code-source JAR is one of the artifacts
   * that were hash-verified from the signed source block. {@code Provider.type()} does not
   * initialize the class; calling {@code get()} is deliberately after this check.
   */
  private static <T> Optional<T> provider(
      Class<T> spi,
      String type,
      Function<T, String> typeOf,
      List<ArtifactAdmission.Verified> admitted,
      boolean requireAdmittedCodeSource) {
    Iterator<ServiceLoader.Provider<T>> it = ServiceLoader.load(spi).stream().iterator();
    while (it.hasNext()) {
      try {
        ServiceLoader.Provider<T> candidate = it.next();
        if (requireAdmittedCodeSource && !codeSourceAdmitted(candidate.type(), admitted)) {
          LOG.log(
              System.Logger.Level.WARNING,
              "skipping unadmitted "
                  + spi.getSimpleName()
                  + " provider class "
                  + candidate.type().getName());
          continue;
        }
        T p = candidate.get();
        if (type.equals(typeOf.apply(p))) {
          return Optional.of(p);
        }
      } catch (ServiceConfigurationError | LinkageError e) {
        LOG.log(
            System.Logger.Level.WARNING,
            "skipping unloadable " + spi.getSimpleName() + " provider: " + e);
      }
    }
    return Optional.empty();
  }

  private static boolean codeSourceAdmitted(
      Class<?> provider, List<ArtifactAdmission.Verified> admitted) {
    try {
      CodeSource source = provider.getProtectionDomain().getCodeSource();
      if (source == null
          || source.getLocation() == null
          || !"file".equalsIgnoreCase(source.getLocation().getProtocol())) {
        return false;
      }
      Path actual = Path.of(source.getLocation().toURI()).toRealPath(LinkOption.NOFOLLOW_LINKS);
      for (ArtifactAdmission.Verified artifact : admitted) {
        if (artifact.path().equals(actual) && "plugin".equalsIgnoreCase(artifact.role())) {
          return true;
        }
      }
      return false;
    } catch (Exception e) {
      return false;
    }
  }

  private static AuditSink tee(AuditSink primary, AuditSink extra) {
    return new AuditSink() {
      @Override
      public void append(Map<String, Object> record) throws Exception {
        primary.append(record); // both must succeed: fail-closed
        extra.append(record);
      }

      @Override
      public void close() {
        try {
          extra.close();
        } catch (Exception ignored) {
          // shutdown
        }
        try {
          primary.close();
        } catch (Exception ignored) {
          // shutdown
        }
      }
    };
  }
}
