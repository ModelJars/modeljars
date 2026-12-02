/*
 * Copyright 2025-2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.modeljars;

import com.integrallis.models.api.BackendConfiguration;
import com.integrallis.models.api.EmbeddingBackend;
import com.integrallis.models.api.ImageInferenceBackend;
import com.integrallis.models.api.InferenceBackend;
import com.integrallis.models.api.OptimizationDecision;
import com.integrallis.models.api.OptimizationStatus;
import com.integrallis.models.api.Pooling;
import com.integrallis.models.api.RerankingModel;
import com.integrallis.models.api.SchemaClassificationModel;
import com.integrallis.models.api.SharedPrefixInferenceBackend;
import com.integrallis.models.api.TextGenerationModel;
import com.integrallis.models.api.TextToSpeechModel;
import com.integrallis.models.audio.ParadeeTextToSpeechModel;
import com.integrallis.models.audio.SopranoTextToSpeechModel;
import com.integrallis.models.backend.nativekernel.RustFfmBackend;
import com.integrallis.models.backend.nativekernel.RustGgufBatchedMatrixKernel;
import com.integrallis.models.backend.nativekernel.RustGlinerClassificationModel;
import com.integrallis.models.backend.purejava.GgufEmbeddingBackend;
import com.integrallis.models.backend.purejava.GgufRerankingModel;
import com.integrallis.models.backend.purejava.LlavaBackend;
import com.integrallis.models.backend.purejava.PureJavaBackend;
import com.integrallis.models.backend.purejava.SafetensorsRerankingModel;
import com.integrallis.models.backend.purejava.plan.RuntimeFingerprint;
import com.integrallis.models.backend.purejava.spi.GgufBatchedMatrixKernel;
import com.integrallis.models.runtime.ActivatedToolCallingModel;
import com.integrallis.models.runtime.ContinuousBatchingOptions;
import com.integrallis.models.runtime.InferencePipeline;
import com.integrallis.models.runtime.chat.VirtualChatModel;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Resolves, verifies, configures, and opens qualified models from ModelJars metadata.
 *
 * <p>Returned models and runtimes own their inference backend and must be closed.
 */
public final class ModelJars {

  /** The context a decision session is sized for, unless a deployment asks for another. */
  private static final String DECISION_CONTEXT_PROPERTY = "models.purejava.maxContextLength";

  /** Long enough for a document and a criterion, short of a cache no decision ever fills. */
  private static final int DECISION_CONTEXT_LENGTH = 8192;

  /**
   * A decision runs exactly one decode step, and that step reads every weight in the model.
   *
   * <p>Profiled on an 8-vCPU EPYC-Milan box: the final forward pass and its vocabulary projection
   * were 47% of a decision's wall time, not because of arithmetic -- it is about 8.6 GFLOP -- but
   * because a single-token pass is bandwidth-bound and streams all 2.55 GiB of weights at roughly
   * 6.4 GB/s. On the native quantized path the same step costs 0.066 s instead of 0.407 s, and a
   * decision falls from 0.849 s to 0.457 s. A deployment setting still wins over this.
   */
  private static final String DECISION_DECODE_PROPERTY = "models.native.quantizedDecode";

  /**
   * The Gated DeltaNet recurrence, on the native chunked scan rather than token by token in Java.
   *
   * <p>This kernel was written, tested and shipped, and nothing ever turned it on. It is off by
   * default because it was evaluated for generation, where a decode step advances one token and a
   * chunked scan has nothing to chunk. A decision is the opposite shape: it prefills its whole
   * question in one batch, and the scan then reads and writes each layer's 4 MiB of recurrent state
   * once for the batch instead of once per token.
   *
   * <p>MEASURED 2026-09-24 on the shipped Qwen3.5-4B. A forward pass over an 18-token question
   * falls from 19.9 to 14.5 ms a token, and a whole decision from 0.540 s to 0.357 s over shared
   * evidence and from 1.135 s to 0.740 s when every case carries its own document -- about 1.5x
   * either way. Over 120 JevBench items it costs one of them: accuracy 0.9000 to 0.8917,
   * Intelligence 88.9 to 88.0, which is this cohort's noise floor, while Calibration improves from
   * 71.7 to 73.0. A deployment setting still wins over this.
   */
  private static final String DECISION_RECURRENCE_PROPERTY = "models.native.gatedDeltaNet";

  private static final String JAVA_BACKEND = "pure-java";
  private static final String NATIVE_BACKEND = "rust-ffm";

  private final ModelJarRegistry models;
  private final ModelRagQualificationRegistry qualifications;
  private final ModelToolQualificationRegistry toolQualifications;
  private final ModelEmbeddingQualificationRegistry embeddingQualifications;
  private final ModelRerankingQualificationRegistry rerankingQualifications;
  private final ModelSpeechQualificationRegistry speechQualifications;
  private final ModelComponentQualificationRegistry componentQualifications;
  private final ModelPerformanceProfileRegistry profiles;
  private final ArtifactInstaller installer;
  private final BackendLoader backendLoader;
  private final ActivatedBackendLoader activatedBackendLoader;
  private final EmbeddingBackendLoader embeddingBackendLoader;
  private final RerankingModelLoader rerankingModelLoader;
  private final SpeechModelLoader speechModelLoader;
  private final Supplier<Map<String, String>> runtimeEnvironment;
  private final Supplier<List<String>> jvmArguments;

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      ActivatedBackendLoader activatedBackendLoader,
      ModelComponentQualificationRegistry componentQualifications,
      Supplier<Map<String, String>> runtimeEnvironment) {
    this(
        models,
        qualifications,
        profiles,
        installer,
        backendLoader,
        activatedBackendLoader,
        componentQualifications,
        runtimeEnvironment,
        () -> ManagementFactory.getRuntimeMXBean().getInputArguments());
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      ActivatedBackendLoader activatedBackendLoader,
      ModelComponentQualificationRegistry componentQualifications,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this(
        models,
        qualifications,
        ModelToolQualificationRegistry.fromClasspath(),
        ModelEmbeddingQualificationRegistry.fromClasspath(),
        ModelRerankingQualificationRegistry.fromClasspath(),
        ModelSpeechQualificationRegistry.fromClasspath(),
        componentQualifications,
        profiles,
        installer,
        backendLoader,
        activatedBackendLoader,
        ModelJars::loadEmbeddingBackend,
        ModelJars::loadRerankingModel,
        ModelJars::loadSpeechModel,
        runtimeEnvironment,
        jvmArguments);
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      Supplier<Map<String, String>> runtimeEnvironment) {
    this(
        models,
        qualifications,
        ModelEmbeddingQualificationRegistry.fromClasspath(),
        profiles,
        installer,
        backendLoader,
        ModelJars::loadEmbeddingBackend,
        runtimeEnvironment,
        () -> ManagementFactory.getRuntimeMXBean().getInputArguments());
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this(
        models,
        qualifications,
        ModelEmbeddingQualificationRegistry.fromClasspath(),
        profiles,
        installer,
        backendLoader,
        ModelJars::loadEmbeddingBackend,
        runtimeEnvironment,
        jvmArguments);
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelEmbeddingQualificationRegistry embeddingQualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      EmbeddingBackendLoader embeddingBackendLoader,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this(
        models,
        qualifications,
        ModelToolQualificationRegistry.fromClasspath(),
        embeddingQualifications,
        ModelRerankingQualificationRegistry.fromClasspath(),
        profiles,
        installer,
        backendLoader,
        embeddingBackendLoader,
        ModelJars::loadRerankingModel,
        runtimeEnvironment,
        jvmArguments);
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelToolQualificationRegistry toolQualifications,
      ModelEmbeddingQualificationRegistry embeddingQualifications,
      ModelRerankingQualificationRegistry rerankingQualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      EmbeddingBackendLoader embeddingBackendLoader,
      RerankingModelLoader rerankingModelLoader,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this(
        models,
        qualifications,
        toolQualifications,
        embeddingQualifications,
        rerankingQualifications,
        ModelSpeechQualificationRegistry.fromClasspath(),
        profiles,
        installer,
        backendLoader,
        embeddingBackendLoader,
        rerankingModelLoader,
        ModelJars::loadSpeechModel,
        runtimeEnvironment,
        jvmArguments);
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelToolQualificationRegistry toolQualifications,
      ModelEmbeddingQualificationRegistry embeddingQualifications,
      ModelRerankingQualificationRegistry rerankingQualifications,
      ModelSpeechQualificationRegistry speechQualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      EmbeddingBackendLoader embeddingBackendLoader,
      RerankingModelLoader rerankingModelLoader,
      SpeechModelLoader speechModelLoader,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this(
        models,
        qualifications,
        toolQualifications,
        embeddingQualifications,
        rerankingQualifications,
        speechQualifications,
        ModelComponentQualificationRegistry.fromClasspath(),
        profiles,
        installer,
        backendLoader,
        ModelJars::loadActivatedBackend,
        embeddingBackendLoader,
        rerankingModelLoader,
        speechModelLoader,
        runtimeEnvironment,
        jvmArguments);
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelToolQualificationRegistry toolQualifications,
      ModelEmbeddingQualificationRegistry embeddingQualifications,
      ModelRerankingQualificationRegistry rerankingQualifications,
      ModelSpeechQualificationRegistry speechQualifications,
      ModelComponentQualificationRegistry componentQualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      ActivatedBackendLoader activatedBackendLoader,
      EmbeddingBackendLoader embeddingBackendLoader,
      RerankingModelLoader rerankingModelLoader,
      SpeechModelLoader speechModelLoader,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this.models = Objects.requireNonNull(models, "models");
    this.qualifications = Objects.requireNonNull(qualifications, "qualifications");
    this.toolQualifications = Objects.requireNonNull(toolQualifications, "toolQualifications");
    this.embeddingQualifications =
        Objects.requireNonNull(embeddingQualifications, "embeddingQualifications");
    this.rerankingQualifications =
        Objects.requireNonNull(rerankingQualifications, "rerankingQualifications");
    this.speechQualifications =
        Objects.requireNonNull(speechQualifications, "speechQualifications");
    this.componentQualifications =
        Objects.requireNonNull(componentQualifications, "componentQualifications");
    this.profiles = Objects.requireNonNull(profiles, "profiles");
    this.installer = Objects.requireNonNull(installer, "installer");
    this.backendLoader = Objects.requireNonNull(backendLoader, "backendLoader");
    this.activatedBackendLoader =
        Objects.requireNonNull(activatedBackendLoader, "activatedBackendLoader");
    this.embeddingBackendLoader =
        Objects.requireNonNull(embeddingBackendLoader, "embeddingBackendLoader");
    this.rerankingModelLoader =
        Objects.requireNonNull(rerankingModelLoader, "rerankingModelLoader");
    this.speechModelLoader = Objects.requireNonNull(speechModelLoader, "speechModelLoader");
    this.runtimeEnvironment = Objects.requireNonNull(runtimeEnvironment, "runtimeEnvironment");
    this.jvmArguments = Objects.requireNonNull(jvmArguments, "jvmArguments");
  }

  ModelJars(
      ModelJarRegistry models,
      ModelRagQualificationRegistry qualifications,
      ModelToolQualificationRegistry toolQualifications,
      ModelEmbeddingQualificationRegistry embeddingQualifications,
      ModelPerformanceProfileRegistry profiles,
      ArtifactInstaller installer,
      BackendLoader backendLoader,
      EmbeddingBackendLoader embeddingBackendLoader,
      Supplier<Map<String, String>> runtimeEnvironment,
      Supplier<List<String>> jvmArguments) {
    this(
        models,
        qualifications,
        toolQualifications,
        embeddingQualifications,
        ModelRerankingQualificationRegistry.fromClasspath(),
        profiles,
        installer,
        backendLoader,
        embeddingBackendLoader,
        ModelJars::loadRerankingModel,
        runtimeEnvironment,
        jvmArguments);
  }

  /**
   * Opens a qualified model using automatic backend selection and the default cache.
   *
   * @param model immutable model selector or generated catalog reference
   * @return ready-to-use text generation model
   */
  public static TextGenerationModel open(ModelJar model) {
    return openRuntime(model).model();
  }

  /**
   * Opens a qualified model with explicit loading controls.
   *
   * @param model immutable model selector or generated catalog reference
   * @param options backend, cache, and network controls
   * @return ready-to-use text generation model
   */
  public static TextGenerationModel open(ModelJar model, ModelLoadOptions options) {
    return openRuntime(model, options).model();
  }

  /**
   * Opens a qualified model and exposes its qualified chat template and evidence.
   *
   * @param model immutable model selector or generated catalog reference
   * @return loaded model runtime with qualification-owned prompt metadata
   */
  public static ModelJarRuntime openRuntime(ModelJar model) {
    return openRuntime(model, ModelLoadOptions.defaults());
  }

  /**
   * Opens a qualified model with explicit loading controls and qualification-owned prompt metadata.
   *
   * @param model immutable model selector or generated catalog reference
   * @param options backend, cache, and network controls
   * @return loaded model runtime with qualification-owned prompt metadata
   */
  public static ModelJarRuntime openRuntime(ModelJar model, ModelLoadOptions options) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader().loadRuntime(model, options);
  }

  /**
   * Opens a qualified model whose independent generation sessions share a continuous scheduler.
   *
   * @param model immutable model selector or generated catalog reference
   * @param batchingOptions explicit scheduler capacity and latency controls
   * @return loaded model runtime with continuous batching enabled for generation sessions
   */
  public static ModelJarRuntime openRuntime(
      ModelJar model, ContinuousBatchingOptions batchingOptions) {
    return openRuntime(model, ModelLoadOptions.defaults(), batchingOptions);
  }

  /**
   * Opens a qualified model with explicit loading and continuous-batching controls.
   *
   * @param model immutable model selector or generated catalog reference
   * @param loadOptions backend, cache, and network controls
   * @param batchingOptions explicit scheduler capacity and latency controls
   * @return loaded model runtime with continuous batching enabled for generation sessions
   */
  public static ModelJarRuntime openRuntime(
      ModelJar model, ModelLoadOptions loadOptions, ContinuousBatchingOptions batchingOptions) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader().loadRuntime(model, loadOptions, batchingOptions);
  }

  /**
   * Opens a virtual model with one qualified chat member and one qualified tool member.
   *
   * <p>The chat member receives prose history with structured tool results represented as user
   * messages. The stateless tool member receives only the current tool-selection turn. Each member
   * retains its own exact prompt and KV state; no cache tensor crosses the model boundary.
   *
   * @param chatModel qualified chat model marker
   * @param toolModel qualified tool-calling model marker
   * @return lifecycle-owning virtual runtime
   */
  public static ModelJarVirtualRuntime openChatToolHybrid(ModelJar chatModel, ModelJar toolModel) {
    ModelLoadOptions javaOptions = ModelLoadOptions.builder().backend(ModelBackend.JAVA).build();
    return openChatToolHybrid(
        chatModel, toolModel, javaOptions, javaOptions, VirtualChatModel.ConstraintFactory.none());
  }

  /**
   * Opens a chat/tool virtual model with explicit member loading and tool-decoding policies.
   *
   * @param chatModel qualified chat model marker
   * @param toolModel qualified tool-calling model marker
   * @param chatOptions loading controls for the chat member
   * @param toolOptions loading controls for the tool member
   * @param toolConstraintFactory optional per-turn constrained-decoding policy for the tool member
   * @return lifecycle-owning virtual runtime
   */
  public static ModelJarVirtualRuntime openChatToolHybrid(
      ModelJar chatModel,
      ModelJar toolModel,
      ModelLoadOptions chatOptions,
      ModelLoadOptions toolOptions,
      VirtualChatModel.ConstraintFactory toolConstraintFactory) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader()
        .loadChatToolHybrid(chatModel, toolModel, chatOptions, toolOptions, toolConstraintFactory);
  }

  /**
   * Opens one qualified base model with a verified Activated-LoRA tool specialist.
   *
   * <p>The returned model loads the base weights once. Its ordinary-chat and activated tool
   * branches fork from the same physical KV-cache prefix; the adapter is a composition component,
   * not a second standalone model.
   *
   * <p>The composition runs on a backend the base is qualified for: pure Java when the base is
   * qualified on it, otherwise the base's qualified native backend. The component's evidence must
   * bind that same backend.
   *
   * @param baseModel qualified base-model marker
   * @param adapter activated-adapter component marker
   * @return lifecycle-owning activated runtime
   */
  public static ModelJarActivatedRuntime openActivatedToolRuntime(
      ModelJar baseModel, ModelJar adapter) {
    return openActivatedToolRuntime(baseModel, adapter, ModelLoadOptions.defaults());
  }

  /**
   * Opens one qualified base model with a verified Activated-LoRA tool specialist and explicit
   * backend, cache, and network controls.
   *
   * <p>{@link ModelBackend#AUTO} prefers pure Java when the base is qualified on it and otherwise
   * selects the base's qualified native backend. An explicitly requested backend must be qualified
   * for the base and bound by the component's evidence, or the call fails without loading anything.
   *
   * @param baseModel qualified base-model marker
   * @param adapter activated-adapter component marker
   * @param options backend, cache, and network controls
   * @return lifecycle-owning activated runtime
   */
  public static ModelJarActivatedRuntime openActivatedToolRuntime(
      ModelJar baseModel, ModelJar adapter, ModelLoadOptions options) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader().loadActivatedToolRuntime(baseModel, adapter, options);
  }

  /**
   * Opens an exact ModelJars marker coordinate using automatic loading controls.
   *
   * @param markerCoordinate complete marker coordinate
   * @return ready-to-use text generation model
   */
  public static TextGenerationModel open(String markerCoordinate) {
    return open(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens an exact marker coordinate with its qualified chat template and evidence.
   *
   * @param markerCoordinate complete marker coordinate
   * @return loaded model runtime with qualification-owned prompt metadata
   */
  public static ModelJarRuntime openRuntime(String markerCoordinate) {
    return openRuntime(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens a ModelJar for typed decisions rather than generation.
   *
   * <p>A decision is answered in one forward pass, reading the logits of the declared options and
   * normalising over just those. Nothing is generated, so there is no JSON to repair and no
   * decoding loop to bound.
   *
   * @param model the marker to resolve, verify and install
   * @return a lifecycle-owning decision runtime
   */
  public static ModelJarDecisionRuntime openDecisionRuntime(ModelJar model) {
    return classpathLoader().loadDecisionRuntime(model, ModelLoadOptions.defaults(), 1.0);
  }

  /**
   * Opens a ModelJar for typed decisions with explicit load options and a calibration temperature.
   *
   * <p>The temperature is applied to the option logits. It belongs to the decision, not to the
   * weights: a temperature fitted on one corpus does not transfer to another, and one fitted on an
   * evaluation set is not a measurement of anything.
   *
   * @param model the marker to resolve, verify and install
   * @param options backend selection and installation options
   * @param temperature calibration temperature, 1.0 for none
   * @return a lifecycle-owning decision runtime
   */
  public static ModelJarDecisionRuntime openDecisionRuntime(
      ModelJar model, ModelLoadOptions options, double temperature) {
    return classpathLoader().loadDecisionRuntime(model, options, temperature);
  }

  /**
   * Opens a ModelJar for typed decisions from its marker coordinate.
   *
   * @param markerCoordinate the exact marker coordinate
   * @return a lifecycle-owning decision runtime
   */
  public static ModelJarDecisionRuntime openDecisionRuntime(String markerCoordinate) {
    return openDecisionRuntime(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens a qualified embedding model using its marker-owned pooling and normalization policy.
   *
   * @param model immutable model selector or generated catalog reference
   * @return ready-to-use embedding backend
   */
  public static EmbeddingBackend openEmbedding(ModelJar model) {
    return openEmbeddingRuntime(model).model();
  }

  /**
   * Opens a qualified embedding model with explicit cache and network controls.
   *
   * @param model immutable model selector or generated catalog reference
   * @param options backend, cache, and network controls
   * @return ready-to-use embedding backend
   */
  public static EmbeddingBackend openEmbedding(ModelJar model, ModelLoadOptions options) {
    return openEmbeddingRuntime(model, options).model();
  }

  /**
   * Opens a qualified embedding model together with its exact descriptor and equivalence evidence.
   *
   * @param model immutable model selector or generated catalog reference
   * @return loaded embedding runtime
   */
  public static ModelJarEmbeddingRuntime openEmbeddingRuntime(ModelJar model) {
    return openEmbeddingRuntime(model, ModelLoadOptions.defaults());
  }

  /**
   * Opens a qualified embedding model together with its exact descriptor and equivalence evidence.
   *
   * @param model immutable model selector or generated catalog reference
   * @param options backend, cache, and network controls
   * @return loaded embedding runtime
   */
  public static ModelJarEmbeddingRuntime openEmbeddingRuntime(
      ModelJar model, ModelLoadOptions options) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader().loadEmbeddingRuntime(model, options);
  }

  /**
   * Opens an exact qualified embedding marker coordinate using automatic loading controls.
   *
   * @param markerCoordinate complete marker coordinate
   * @return ready-to-use embedding backend
   */
  public static EmbeddingBackend openEmbedding(String markerCoordinate) {
    return openEmbedding(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens an exact qualified embedding marker coordinate and exposes its evidence.
   *
   * @param markerCoordinate complete marker coordinate
   * @return loaded embedding runtime
   */
  public static ModelJarEmbeddingRuntime openEmbeddingRuntime(String markerCoordinate) {
    return openEmbeddingRuntime(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens a qualified cross-encoder reranker.
   *
   * @param model marker coordinate to resolve
   * @return ready-to-use reranking model
   */
  public static RerankingModel openReranker(ModelJar model) {
    return openRerankingRuntime(model).model();
  }

  /**
   * Opens a qualified cross-encoder reranker with explicit cache and network controls.
   *
   * @param model marker coordinate to resolve
   * @param options cache, network, and backend controls
   * @return ready-to-use reranking model
   */
  public static RerankingModel openReranker(ModelJar model, ModelLoadOptions options) {
    return openRerankingRuntime(model, options).model();
  }

  /**
   * Opens a qualified cross-encoder reranker and exposes its exact evidence.
   *
   * @param model marker coordinate to resolve
   * @return loaded reranking runtime
   */
  public static ModelJarRerankingRuntime openRerankingRuntime(ModelJar model) {
    return openRerankingRuntime(model, ModelLoadOptions.defaults());
  }

  /**
   * Opens a qualified cross-encoder reranker and exposes its exact evidence.
   *
   * @param model marker coordinate to resolve
   * @param options cache, network, and backend controls
   * @return loaded reranking runtime
   */
  public static ModelJarRerankingRuntime openRerankingRuntime(
      ModelJar model, ModelLoadOptions options) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader().loadRerankingRuntime(model, options);
  }

  /**
   * Opens an exact qualified reranker marker coordinate.
   *
   * @param markerCoordinate complete marker coordinate
   * @return ready-to-use reranking model
   */
  public static RerankingModel openReranker(String markerCoordinate) {
    return openReranker(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens an exact qualified reranker marker coordinate and exposes its evidence.
   *
   * @param markerCoordinate complete marker coordinate
   * @return loaded reranking runtime
   */
  public static ModelJarRerankingRuntime openRerankingRuntime(String markerCoordinate) {
    return openRerankingRuntime(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens a qualified text-to-speech model.
   *
   * @param model marker coordinate to resolve
   * @return ready-to-use speech model
   */
  public static TextToSpeechModel openSpeech(ModelJar model) {
    return openSpeechRuntime(model).model();
  }

  /**
   * Opens a qualified text-to-speech model with explicit cache, network, and backend controls.
   *
   * @param model marker coordinate to resolve
   * @param options cache, network, and backend controls
   * @return ready-to-use speech model
   */
  public static TextToSpeechModel openSpeech(ModelJar model, ModelLoadOptions options) {
    return openSpeechRuntime(model, options).model();
  }

  /**
   * Opens a qualified speech model and exposes the exact admission evidence.
   *
   * @param model marker coordinate to resolve
   * @return loaded speech runtime
   */
  public static ModelJarSpeechRuntime openSpeechRuntime(ModelJar model) {
    return openSpeechRuntime(model, ModelLoadOptions.defaults());
  }

  /**
   * Opens a qualified speech model and exposes the exact admission evidence.
   *
   * @param model marker coordinate to resolve
   * @param options cache, network, and backend controls
   * @return loaded speech runtime
   */
  public static ModelJarSpeechRuntime openSpeechRuntime(ModelJar model, ModelLoadOptions options) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader().loadSpeechRuntime(model, options);
  }

  /**
   * Opens an exact qualified speech marker coordinate.
   *
   * @param markerCoordinate complete marker coordinate
   * @return ready-to-use speech model
   */
  public static TextToSpeechModel openSpeech(String markerCoordinate) {
    return openSpeech(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens an exact qualified speech marker coordinate and exposes its evidence.
   *
   * @param markerCoordinate complete marker coordinate
   * @return loaded speech runtime
   */
  public static ModelJarSpeechRuntime openSpeechRuntime(String markerCoordinate) {
    return openSpeechRuntime(ModelJar.of(markerCoordinate));
  }

  TextGenerationModel load(ModelJar model, ModelLoadOptions options) {
    return loadRuntime(model, options).model();
  }

  ModelJarRuntime loadRuntime(ModelJar model, ModelLoadOptions options) {
    return loadRuntimeConfigured(model, options, null);
  }

  ModelJarRuntime loadRuntime(
      ModelJar model,
      ModelLoadOptions options,
      ContinuousBatchingOptions continuousBatchingOptions) {
    Objects.requireNonNull(continuousBatchingOptions, "continuousBatchingOptions");
    return loadRuntimeConfigured(model, options, continuousBatchingOptions);
  }

  ModelJarVirtualRuntime loadChatToolHybrid(
      ModelJar chatModel,
      ModelJar toolModel,
      ModelLoadOptions chatOptions,
      ModelLoadOptions toolOptions,
      VirtualChatModel.ConstraintFactory toolConstraintFactory) {
    Objects.requireNonNull(chatModel, "chatModel");
    Objects.requireNonNull(toolModel, "toolModel");
    Objects.requireNonNull(chatOptions, "chatOptions");
    Objects.requireNonNull(toolOptions, "toolOptions");
    Objects.requireNonNull(toolConstraintFactory, "toolConstraintFactory");

    ModelJarRuntime chatRuntime = loadRuntime(chatModel, chatOptions);
    ModelJarRuntime toolRuntime = null;
    try {
      toolRuntime = loadRuntime(toolModel, toolOptions);
      VirtualChatModel virtualModel =
          VirtualChatModel.builder()
              .selector(
                  turn -> {
                    if (!turn.taskType().isBlank()) {
                      return VirtualChatModel.Selector.byCapability().select(turn);
                    }
                    if (turn.input().role() == com.integrallis.models.runtime.chat.ChatRole.TOOL) {
                      return new VirtualChatModel.Selection(
                          "chat", "tool result narration", "chat");
                    }
                    if (!turn.tools().isEmpty()) {
                      return new VirtualChatModel.Selection(
                          "tools", "declared tools available", "tool-use");
                    }
                    return new VirtualChatModel.Selection("chat", "ordinary conversation", "chat");
                  })
              .member(
                  "chat",
                  java.util.Set.of("chat"),
                  chatRuntime.chatTemplate(),
                  chatRuntime::openGenerationSession,
                  VirtualChatModel.ContextProjection.toolResultsAsUser())
              .member(
                  "tools",
                  java.util.Set.of("tool-use"),
                  toolRuntime.chatTemplate(),
                  toolRuntime::openGenerationSession,
                  toolConstraintFactory,
                  VirtualChatModel.ContextProjection.currentTurn())
              .build();
      return new ModelJarVirtualRuntime(chatRuntime, toolRuntime, virtualModel);
    } catch (RuntimeException | Error failure) {
      if (toolRuntime != null) {
        try {
          toolRuntime.close();
        } catch (RuntimeException | Error closeFailure) {
          failure.addSuppressed(closeFailure);
        }
      }
      try {
        chatRuntime.close();
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  ModelJarActivatedRuntime loadActivatedToolRuntime(
      ModelJar baseModel, ModelJar adapter, ModelLoadOptions options) {
    Objects.requireNonNull(baseModel, "baseModel");
    Objects.requireNonNull(adapter, "adapter");
    Objects.requireNonNull(options, "options");

    ModelJarDescriptor baseDescriptor =
        models
            .resolve(baseModel)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + baseModel));
    ModelJarDescriptor adapterDescriptor =
        models
            .resolve(adapter)
            .orElseThrow(
                () -> new ModelJarException("No activated-adapter component matched " + adapter));

    ModelExecutionQualification qualification =
        selectActivatedQualification(baseDescriptor, options.backend());
    String selectedBackend = qualification.backend();
    ModelComponentQualificationRegistry.Entry componentQualification =
        requireActivatedAdapter(baseDescriptor, adapterDescriptor, selectedBackend);

    List<String> activeJvmArguments = List.copyOf(jvmArguments.get());
    requireNativeAccess(selectedBackend, activeJvmArguments);
    Path baseArtifact = installer.install(baseDescriptor, options);
    Path adapterDirectory = installer.install(adapterDescriptor, options);
    Map<String, String> runtime = Map.copyOf(runtimeEnvironment.get());
    BackendConfiguration configuration =
        configuration(baseDescriptor, qualification, runtime, activeJvmArguments, options);
    SharedPrefixInferenceBackend backend =
        activatedBackendLoader.load(selectedBackend, baseArtifact, adapterDirectory, configuration);
    ActivatedToolCallingModel model = null;
    try {
      model =
          new ActivatedToolCallingModel(
              backend, componentQualification.minimumSharedPrefixTokens());
      return new ModelJarActivatedRuntime(model, baseDescriptor, adapterDescriptor, qualification);
    } catch (RuntimeException | Error failure) {
      try {
        if (model == null) {
          backend.close();
        } else {
          model.close();
        }
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  private ModelComponentQualificationRegistry.Entry requireActivatedAdapter(
      ModelJarDescriptor baseDescriptor, ModelJarDescriptor descriptor, String selectedBackend) {
    boolean valid =
        descriptor.format().equals("safetensors")
            && !descriptor.files().isEmpty()
            && descriptor.capabilities().contains("composition-component")
            && descriptor.features().contains("multi-file-artifact")
            && descriptor.features().contains("activated-lora-adapter");
    if (!valid) {
      throw new ModelJarException(
          "ModelJar "
              + descriptor.markerCoordinate()
              + " is not an activated-lora-adapter composition component");
    }
    ModelComponentQualificationRegistry.Entry componentQualification =
        componentQualifications
            .qualificationFor(descriptor, baseDescriptor)
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "ModelJar "
                            + descriptor.markerCoordinate()
                            + " has no qualified component evidence bound to base "
                            + baseDescriptor.markerCoordinate()));
    if (!componentQualification.backend().equals(selectedBackend)) {
      throw new ModelJarException(
          "Activated component "
              + descriptor.markerCoordinate()
              + " binds "
              + componentQualification.backend()
              + " evidence, but base "
              + baseDescriptor.markerCoordinate()
              + " was selected on "
              + selectedBackend
              + "; a component and its base must be qualified on the same backend");
    }
    if (!descriptor.supportsBackend(selectedBackend)) {
      throw new ModelJarException(
          "Activated component "
              + descriptor.markerCoordinate()
              + " does not advertise "
              + selectedBackend
              + " support required by base "
              + baseDescriptor.markerCoordinate()
              + "; it advertises "
              + advertisedBackends(descriptor));
    }
    return componentQualification;
  }

  /**
   * Refuses a model that is not a text generator, before anything is downloaded or loaded.
   *
   * <p>Guards both generative entry points. {@code openDecisionRuntime} needs it as much as {@code
   * openRuntime} does, because it loads the same {@link
   * com.integrallis.models.api.InferenceBackend} and only configures it to decode a decision.
   *
   * <p>A descriptor's {@code backends} map says which decoder can execute the artifact, not that it
   * can be driven as a text generator, and this is the only place that distinction is enforced. A
   * typed-decision model is the case that makes it matter: the pure-Java decoder does run Laya, so
   * the map says {@code pure-java}, but {@code PureJavaBackend} dispatches {@code bert} and {@code
   * nomic-bert} and not {@code modern-bert}. Without this check the call reaches the loader and
   * fails there on an unsupported architecture -- after downloading 449 MB of weights, and with a
   * message that names neither the real reason nor the call that would have worked.
   */
  static void requireGenerativeModel(ModelJarDescriptor descriptor, String entryPoint) {
    if (descriptor.capabilities().contains("text-generation")) {
      return;
    }
    if (descriptor.capabilities().contains("typed-decision")) {
      // openDecisionRuntime reaches here too, and telling its caller that their model "is not a
      // text generator" answers a question they did not ask: they asked for a decision runtime.
      // That runtime drives a generative backend in a constrained mode, which this model has no
      // decoder for, so the refusal has to name the route that does work either way.
      String why =
          "openDecisionRuntime".equals(entryPoint)
              ? " is a typed-decision model whose decoder is not a generative backend, so the"
                  + " constrained-decoding decision runtime cannot serve it"
              : " is a typed-decision model, not a text generator: it answers one typed question"
                  + " in a single non-autoregressive pass and has no continuation to stream";
      throw new ModelJarException(
          descriptor.markerCoordinate()
              + why
              + ". Install it with ModelJarInstaller.install(model) or find a cached copy with"
              + " ModelJarsCatalog.locate(id), then open that path with"
              + " ModernBertDecisionModel.open(path) in the pure-Java decoder.");
    }
    throw new ModelJarException(
        descriptor.markerCoordinate()
            + " does not advertise text-generation, so it cannot be opened through "
            + entryPoint
            + "; it advertises "
            + String.join(", ", descriptor.capabilities()));
  }

  private static String advertisedBackends(ModelJarDescriptor descriptor) {
    List<String> advertised =
        Stream.of(JAVA_BACKEND, NATIVE_BACKEND)
            .filter(descriptor::supportsBackend)
            .sorted()
            .toList();
    return advertised.isEmpty() ? "no execution backend" : String.join(", ", advertised);
  }

  private ModelJarRuntime loadRuntimeConfigured(
      ModelJar model,
      ModelLoadOptions options,
      ContinuousBatchingOptions continuousBatchingOptions) {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(options, "options");
    ModelJarDescriptor descriptor =
        models
            .resolve(model)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + model));
    requireGenerativeModel(descriptor, "openRuntime");
    ModelExecutionQualification qualification = selectQualification(descriptor, options.backend());
    String backend = qualification.backend();
    List<String> activeJvmArguments = List.copyOf(jvmArguments.get());
    requireNativeAccess(backend, activeJvmArguments);
    Path artifact = installer.install(descriptor, options);
    Map<String, String> runtime = Map.copyOf(runtimeEnvironment.get());
    BackendConfiguration configuration =
        configuration(descriptor, qualification, runtime, activeJvmArguments, options);
    InferenceBackend loadedBackend = backendLoader.load(backend, artifact, configuration);
    InferencePipeline pipeline;
    try {
      pipeline =
          continuousBatchingOptions == null
              ? new InferencePipeline(loadedBackend)
              : new InferencePipeline(loadedBackend, continuousBatchingOptions);
    } catch (RuntimeException | Error failure) {
      try {
        loadedBackend.close();
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    return new ModelJarRuntime(pipeline, descriptor, qualification);
  }

  ModelJarDecisionRuntime loadDecisionRuntime(
      ModelJar model, ModelLoadOptions options, double temperature) {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(options, "options");
    ModelJarDescriptor descriptor =
        models
            .resolve(model)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + model));
    requireGenerativeModel(descriptor, "openDecisionRuntime");
    ModelExecutionQualification qualification = selectQualification(descriptor, options.backend());
    String backend = qualification.backend();
    List<String> activeJvmArguments = List.copyOf(jvmArguments.get());
    requireNativeAccess(backend, activeJvmArguments);
    Path artifact = installer.install(descriptor, options);
    Map<String, String> runtime = Map.copyOf(runtimeEnvironment.get());
    BackendConfiguration configuration =
        decisionConfiguration(
            configuration(descriptor, qualification, runtime, activeJvmArguments, options));
    InferenceBackend loadedBackend = backendLoader.load(backend, artifact, configuration);
    try {
      return new ModelJarDecisionRuntime(loadedBackend, descriptor, qualification, temperature);
    } catch (RuntimeException | Error failure) {
      try {
        loadedBackend.close();
      } catch (RuntimeException | Error closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  ModelJarEmbeddingRuntime loadEmbeddingRuntime(ModelJar model, ModelLoadOptions options) {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(options, "options");
    ModelJarDescriptor descriptor =
        models
            .resolve(model)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + model));
    ModelEmbeddingQualificationRegistry.Entry qualification =
        selectEmbeddingQualification(descriptor, options.backend());
    Path artifact = installer.install(descriptor, options);
    Map<String, String> environment = new LinkedHashMap<>(runtimeEnvironment.get());
    environment.put("modeljars-marker", descriptor.markerCoordinate().toString());
    environment.put("modeljars-artifact-sha256", qualification.artifactSha256());
    environment.put("modeljars-qualification-workload", "oracle-equivalence-v1");
    EmbeddingBackend backend =
        embeddingBackendLoader.load(
            artifact,
            qualification,
            new BackendConfiguration(environment, Map.of(), List.of(), Map.of()));
    return new ModelJarEmbeddingRuntime(backend, descriptor, qualification);
  }

  ModelJarRerankingRuntime loadRerankingRuntime(ModelJar model, ModelLoadOptions options) {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(options, "options");
    ModelJarDescriptor descriptor =
        models
            .resolve(model)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + model));
    ModelRerankingQualificationRegistry.Entry qualification =
        selectRerankingQualification(descriptor, options.backend());
    Path artifact = installer.install(descriptor, options);
    RerankingModel reranker = rerankingModelLoader.load(artifact, descriptor, qualification);
    return new ModelJarRerankingRuntime(reranker, descriptor, qualification);
  }

  /**
   * Opens a qualified schema classifier with default load options.
   *
   * @param model model identifier
   * @return owned classifier runtime and its exact qualification evidence
   */
  public static ModelJarClassificationRuntime openClassificationRuntime(ModelJar model) {
    return openClassificationRuntime(model, ModelLoadOptions.defaults());
  }

  /**
   * Opens a qualified schema classifier with explicit load options.
   *
   * @param model model identifier
   * @param options installation and backend options
   * @return owned classifier runtime and its exact qualification evidence
   */
  public static ModelJarClassificationRuntime openClassificationRuntime(
      ModelJar model, ModelLoadOptions options) {
    return classpathLoader()
        .loadClassificationRuntime(
            model,
            options,
            ModelClassificationQualificationRegistry.fromClasspath(),
            RustGlinerClassificationModel::load);
  }

  /**
   * Opens a qualified schema classifier from a marker coordinate.
   *
   * @param markerCoordinate model marker Maven coordinate
   * @return owned classifier runtime and its exact qualification evidence
   */
  public static ModelJarClassificationRuntime openClassificationRuntime(String markerCoordinate) {
    return openClassificationRuntime(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens an owned classifier; callers must close the returned model.
   *
   * @param model model identifier
   * @return loaded schema classifier
   */
  public static SchemaClassificationModel openClassifier(ModelJar model) {
    return openClassificationRuntime(model).model();
  }

  /**
   * Opens an owned classifier with explicit load options.
   *
   * @param model model identifier
   * @param options installation and backend options
   * @return loaded schema classifier, which the caller must close
   */
  public static SchemaClassificationModel openClassifier(ModelJar model, ModelLoadOptions options) {
    return openClassificationRuntime(model, options).model();
  }

  /**
   * Opens a qualified two-file image-question runtime from classpath marker and evidence resources.
   *
   * @param model model marker selector
   * @return owned vision runtime
   */
  public static ModelJarVisionRuntime openVisionRuntime(ModelJar model) {
    return openVisionRuntime(model, ModelLoadOptions.defaults());
  }

  /**
   * Opens a qualified image-question model from its marker coordinate.
   *
   * @param markerCoordinate model marker Maven coordinate
   * @return owned vision runtime
   */
  public static ModelJarVisionRuntime openVisionRuntime(String markerCoordinate) {
    return openVisionRuntime(ModelJar.of(markerCoordinate));
  }

  /**
   * Opens and verifies both the text model and its qualified vision projector.
   *
   * @param model model marker selector
   * @param options cache, offline and backend selection controls
   * @return owned vision runtime
   */
  public static ModelJarVisionRuntime openVisionRuntime(ModelJar model, ModelLoadOptions options) {
    requireVectorModule(ModuleLayer.boot().findModule("jdk.incubator.vector").isPresent());
    return classpathLoader()
        .loadVisionRuntime(
            model,
            options,
            ModelVisionQualificationRegistry.fromClasspath(),
            ModelJars::loadVisionBackend);
  }

  private static ImageInferenceBackend loadVisionBackend(Path text, Path projector) {
    return requireQualifiedVisionKernels(LlavaBackend.load(text, projector));
  }

  static ImageInferenceBackend requireQualifiedVisionKernels(ImageInferenceBackend backend) {
    try {
      var diagnostics = backend.diagnostics();
      boolean nativeVision =
          diagnostics.environment().getOrDefault("vision-projections", "").startsWith("rust-");
      boolean nativeAttention =
          "NativeCausalAttention".equals(diagnostics.environment().get("decoder-attention"));
      boolean nativeDecoder =
          diagnostics.optimizations().stream()
              .anyMatch(
                  decision ->
                      decision.id().equals("grouped-projections")
                          && decision.status() == OptimizationStatus.ENABLED
                          // The llava-vqa-v1 evidence requires this numerical contract.
                          // Older native kernels and unsupported CPUs can still report
                          // rust-ffm while using a different reduction order.
                          && "rust-ffm-quantized-v16-packed-q4-k"
                              .equals(decision.settings().get("implementation")));
      if (!nativeVision || !nativeDecoder || !nativeAttention)
        throw new ModelJarException(
            "Qualified vision execution requires reference K-quant decoder arithmetic"
                + " and native encoder and attention kernels");
      return backend;
    } catch (RuntimeException | Error failure) {
      try (backend) {
        throw failure;
      }
    }
  }

  ModelJarVisionRuntime loadVisionRuntime(
      ModelJar model,
      ModelLoadOptions options,
      ModelVisionQualificationRegistry registry,
      VisionBackendLoader loader) {
    Objects.requireNonNull(options, "options");
    var descriptor =
        models
            .resolve(Objects.requireNonNull(model, "model"))
            .orElseThrow(() -> new ModelJarException("No ModelJar matched " + model));
    if (options.backend() == ModelBackend.JAVA)
      throw new ModelJarException("Vision evidence requires the native backend");
    var qualification =
        registry
            .qualificationFor(descriptor)
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "No qualified vision execution for " + descriptor.markerCoordinate()));
    requireNativeAccess(NATIVE_BACKEND, List.copyOf(jvmArguments.get()));
    Path snapshot = installer.install(descriptor, options);
    Path text = visionFile(snapshot, descriptor, "weights");
    Path projector = visionFile(snapshot, descriptor, "vision-projector");
    return new ModelJarVisionRuntime(loader.load(text, projector), descriptor, qualification);
  }

  private static Path visionFile(Path snapshot, ModelJarDescriptor descriptor, String role) {
    return snapshot.resolve(
        descriptor.files().stream()
            .filter(f -> f.role().equals(role))
            .findFirst()
            .orElseThrow(() -> new ModelJarException("Missing vision artifact role " + role))
            .path());
  }

  @FunctionalInterface
  interface VisionBackendLoader {
    ImageInferenceBackend load(Path text, Path projector);
  }

  ModelJarClassificationRuntime loadClassificationRuntime(
      ModelJar model,
      ModelLoadOptions options,
      ModelClassificationQualificationRegistry registry,
      ClassificationModelLoader loader) {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(options, "options");
    ModelJarDescriptor descriptor =
        models
            .resolve(model)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + model));
    var qualification =
        registry
            .qualificationFor(descriptor)
            .filter(
                entry ->
                    options.backend() == ModelBackend.AUTO
                        || entry.backend().equals(options.backend().backendId()))
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "ModelJar "
                            + descriptor.markerCoordinate()
                            + " has no qualified schema classification execution for "
                            + options.backend()));
    requireNativeAccess(qualification.backend(), List.copyOf(jvmArguments.get()));
    Path snapshot = installer.install(descriptor, options);
    try {
      return new ModelJarClassificationRuntime(loader.load(snapshot), descriptor, qualification);
    } catch (IOException failure) {
      throw new ModelJarException(
          "Cannot open qualified classification snapshot " + snapshot, failure);
    }
  }

  @FunctionalInterface
  interface ClassificationModelLoader {
    SchemaClassificationModel load(Path snapshot) throws IOException;
  }

  ModelJarSpeechRuntime loadSpeechRuntime(ModelJar model, ModelLoadOptions options) {
    Objects.requireNonNull(model, "model");
    Objects.requireNonNull(options, "options");
    ModelJarDescriptor descriptor =
        models
            .resolve(model)
            .orElseThrow(() -> new ModelJarException("No qualified ModelJar matched " + model));
    ModelSpeechQualificationRegistry.Entry qualification =
        selectSpeechQualification(descriptor, options.backend());
    requireNativeAccess(qualification.backend(), List.copyOf(jvmArguments.get()));
    Path artifact = installer.install(descriptor, options);
    TextToSpeechModel speech = speechModelLoader.load(artifact, descriptor, qualification);
    return new ModelJarSpeechRuntime(speech, descriptor, qualification);
  }

  static void requireVectorModule(boolean available) {
    if (!available) {
      throw new ModelJarException(
          "ModelJars local inference requires the JDK Vector module. Restart with Java 25 or newer and "
              + "--add-modules=jdk.incubator.vector");
    }
  }

  static void requireNativeAccess(String backend, List<String> activeJvmArguments) {
    if (!NATIVE_BACKEND.equals(backend)) {
      return;
    }
    boolean enabled =
        activeJvmArguments.stream()
            .filter(argument -> argument.startsWith("--enable-native-access="))
            .map(argument -> argument.substring("--enable-native-access=".length()))
            .flatMap(value -> java.util.Arrays.stream(value.split(",")))
            .anyMatch("ALL-UNNAMED"::equals);
    if (!enabled) {
      throw new ModelJarException(
          "The qualified rust-ffm backend requires native access. Restart with Java 25 or newer and "
              + "--enable-native-access=ALL-UNNAMED, or explicitly select ModelBackend.JAVA "
              + "when that backend is qualified");
    }
  }

  private List<ModelExecutionQualification> productionQualifications(
      ModelJarDescriptor descriptor) {
    return Stream.<ModelExecutionQualification>concat(
            qualifications.qualificationsFor(descriptor).stream(),
            toolQualifications.qualificationsFor(descriptor).stream())
        .filter(ModelExecutionQualification::productionUsable)
        .toList();
  }

  private static String qualifiedBackends(List<ModelExecutionQualification> candidates) {
    List<String> backends =
        candidates.stream().map(ModelExecutionQualification::backend).distinct().sorted().toList();
    return backends.isEmpty() ? "none" : String.join(", ", backends);
  }

  /**
   * Selects the qualification an activated composition runs on.
   *
   * <p>An explicit backend must be qualified for the base. Automatic selection prefers pure Java
   * when the base is qualified on it and otherwise uses the qualified native backend; it never
   * falls back to an unqualified backend.
   */
  private ModelExecutionQualification selectActivatedQualification(
      ModelJarDescriptor descriptor, ModelBackend requestedBackend) {
    if (requestedBackend != ModelBackend.AUTO) {
      return selectQualification(descriptor, requestedBackend);
    }
    List<ModelExecutionQualification> candidates = productionQualifications(descriptor);
    return candidates.stream()
        .filter(candidate -> JAVA_BACKEND.equals(candidate.backend()))
        .findFirst()
        .or(
            () ->
                candidates.stream()
                    .filter(candidate -> NATIVE_BACKEND.equals(candidate.backend()))
                    .findFirst())
        .orElseThrow(
            () ->
                new ModelJarException(
                    "ModelJar "
                        + descriptor.markerCoordinate()
                        + " has no qualified "
                        + JAVA_BACKEND
                        + " or "
                        + NATIVE_BACKEND
                        + " execution for an activated composition; qualified backends: "
                        + qualifiedBackends(candidates)));
  }

  private ModelExecutionQualification selectQualification(
      ModelJarDescriptor descriptor, ModelBackend requestedBackend) {
    List<ModelExecutionQualification> candidates = productionQualifications(descriptor);
    if (requestedBackend != ModelBackend.AUTO) {
      String backend = requestedBackend.backendId();
      return candidates.stream()
          .filter(candidate -> candidate.backend().equals(backend))
          .findFirst()
          .orElseThrow(
              () ->
                  new ModelJarException(
                      "ModelJar "
                          + descriptor.markerCoordinate()
                          + " has no qualified "
                          + backend
                          + " execution; qualified backends: "
                          + qualifiedBackends(candidates)));
    }
    return candidates.stream()
        .min(
            Comparator.comparingDouble(ModelExecutionQualification::p95EndToEndMillis)
                .thenComparing(ModelExecutionQualification::backend)
                .thenComparing(ModelExecutionQualification::workload))
        .orElseThrow(
            () ->
                new ModelJarException(
                    "ModelJar "
                        + descriptor.markerCoordinate()
                        + " has no production qualification"));
  }

  private ModelEmbeddingQualificationRegistry.Entry selectEmbeddingQualification(
      ModelJarDescriptor descriptor, ModelBackend requestedBackend) {
    String artifactSha256 =
        descriptor
            .sha256()
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "Embedding ModelJar "
                            + descriptor.markerCoordinate()
                            + " has no pinned artifact digest"));
    return embeddingQualifications.qualified().stream()
        .filter(candidate -> candidate.modelId().equals(descriptor.alias()))
        .filter(candidate -> candidate.artifactSha256().equalsIgnoreCase(artifactSha256))
        .filter(
            candidate ->
                requestedBackend == ModelBackend.AUTO
                    || candidate.backend().equals(requestedBackend.backendId()))
        .findFirst()
        .orElseThrow(
            () ->
                new ModelJarException(
                    "ModelJar "
                        + descriptor.markerCoordinate()
                        + " has no qualified "
                        + (requestedBackend == ModelBackend.AUTO
                            ? "embedding execution"
                            : requestedBackend.backendId() + " embedding execution")));
  }

  private ModelRerankingQualificationRegistry.Entry selectRerankingQualification(
      ModelJarDescriptor descriptor, ModelBackend requestedBackend) {
    String artifactSha256 =
        descriptor
            .sha256()
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "Reranking ModelJar "
                            + descriptor.markerCoordinate()
                            + " has no pinned artifact digest"));
    return rerankingQualifications.qualified().stream()
        .filter(candidate -> candidate.modelId().equals(descriptor.alias()))
        .filter(candidate -> candidate.artifactSha256().equalsIgnoreCase(artifactSha256))
        .filter(
            candidate ->
                requestedBackend == ModelBackend.AUTO
                    || candidate.backend().equals(requestedBackend.backendId()))
        .findFirst()
        .orElseThrow(
            () ->
                new ModelJarException(
                    "ModelJar "
                        + descriptor.markerCoordinate()
                        + " has no qualified "
                        + (requestedBackend == ModelBackend.AUTO
                            ? "reranking execution"
                            : requestedBackend.backendId() + " reranking execution")));
  }

  private ModelSpeechQualificationRegistry.Entry selectSpeechQualification(
      ModelJarDescriptor descriptor, ModelBackend requestedBackend) {
    String artifactSha256 =
        descriptor
            .sha256()
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "Speech ModelJar "
                            + descriptor.markerCoordinate()
                            + " has no pinned artifact digest"));
    return speechQualifications.qualified().stream()
        .filter(candidate -> candidate.modelId().equals(descriptor.alias()))
        .filter(candidate -> candidate.artifactSha256().equalsIgnoreCase(artifactSha256))
        .filter(
            candidate ->
                requestedBackend == ModelBackend.AUTO
                    || candidate.backend().equals(requestedBackend.backendId()))
        .min(
            Comparator.comparingDouble(ModelSpeechQualificationRegistry.Entry::p95RealTimeFactor)
                .thenComparing(ModelSpeechQualificationRegistry.Entry::backend))
        .orElseThrow(
            () ->
                new ModelJarException(
                    "ModelJar "
                        + descriptor.markerCoordinate()
                        + " has no qualified "
                        + (requestedBackend == ModelBackend.AUTO
                            ? "speech execution"
                            : requestedBackend.backendId() + " speech execution")));
  }

  /**
   * Sizes a decision session for evidence and a criterion rather than for the model's own maximum.
   *
   * <p>A decision reads a document and a question; it never fills a long-context window. Left at
   * Qwen3.5's 262,144 tokens the key and value cache alone is about 17 GB, so opening the runtime
   * on a default heap dies before the first answer -- which is what the CLI's own generated demo
   * did. A deployment setting still wins, because this is a recommendation.
   */
  private static BackendConfiguration decisionConfiguration(BackendConfiguration configuration) {
    Map<String, String> recommendations = new LinkedHashMap<>(configuration.recommendations());
    recommendations.putIfAbsent(
        DECISION_CONTEXT_PROPERTY, Integer.toString(DECISION_CONTEXT_LENGTH));
    recommendations.putIfAbsent(DECISION_DECODE_PROPERTY, "true");
    recommendations.putIfAbsent(DECISION_RECURRENCE_PROPERTY, "true");
    if (recommendations.equals(configuration.recommendations())) {
      return configuration;
    }
    return new BackendConfiguration(
        configuration.environment(),
        recommendations,
        configuration.optimizations(),
        configuration.overrides());
  }

  private BackendConfiguration configuration(
      ModelJarDescriptor descriptor,
      ModelExecutionQualification qualification,
      Map<String, String> runtime,
      List<String> activeJvmArguments,
      ModelLoadOptions options) {
    List<ModelPerformanceProfile> safeProfiles =
        profiles.matching(descriptor, qualification.backend(), runtime).stream()
            .filter(ModelPerformanceProfile::safeForAutomaticSelection)
            .sorted(
                Comparator.comparingInt(
                        (ModelPerformanceProfile profile) -> profile.runtimeSelector().size())
                    .reversed()
                    .thenComparing(ModelPerformanceProfile::id))
            .toList();
    List<ModelPerformanceProfile> applicableProfiles =
        safeProfiles.stream()
            .filter(
                profile ->
                    profile
                        .javaLaunch()
                        .map(launch -> launch.missingArguments(activeJvmArguments).isEmpty())
                        .orElse(true))
            .toList();
    Map<String, String> environment = new LinkedHashMap<>(runtime);
    environment.put("modeljars-marker", descriptor.markerCoordinate().toString());
    environment.put("modeljars-artifact-sha256", qualification.artifactSha256());
    environment.put("modeljars-qualification-workload", qualification.workload());

    List<OptimizationDecision> decisions = new ArrayList<>();
    List<ModelPerformanceProfile> launchBlockedProfiles =
        safeProfiles.stream().filter(profile -> !applicableProfiles.contains(profile)).toList();
    if (!launchBlockedProfiles.isEmpty()) {
      decisions.add(launchBlockedDecision(launchBlockedProfiles, activeJvmArguments));
    }
    Map<String, String> recommendations =
        new LinkedHashMap<>(mergeRecommendations(applicableProfiles));
    if (qualification instanceof ModelRagQualification rag && rag.contextLength() > 0) {
      recommendations.putIfAbsent(
          "models.purejava.maxContextLength", Integer.toString(rag.contextLength()));
      decisions.add(
          new OptimizationDecision(
              "qualified-session-context",
              OptimizationStatus.ENABLED,
              "size the session for its tested context; an explicit deployment setting takes precedence",
              Map.of("contextLength", Integer.toString(rag.contextLength()))));
    }
    decisions.add(
        profileSelectionDecision(safeProfiles, applicableProfiles, qualification.backend()));
    // A caller's bound is a claim about this runtime, not about the model: it goes in the override
    // tier, above the JVM system property and the catalog's recommendation (models#357 ask 1).
    Map<String, String> overrides = Map.of();
    if (options.boundsContext()) {
      String bound = Integer.toString(options.maxContextLength());
      overrides = Map.of(ModelLoadOptions.MAX_CONTEXT_LENGTH_PROPERTY, bound);
      decisions.add(
          new OptimizationDecision(
              "caller-bound-session-context",
              OptimizationStatus.ENABLED,
              "size the session for the caller's bound; it outranks the deployment property and"
                  + " the qualified recommendation for this runtime only",
              Map.of("contextLength", bound)));
    }
    return new BackendConfiguration(environment, recommendations, decisions, overrides);
  }

  private static OptimizationDecision launchBlockedDecision(
      List<ModelPerformanceProfile> profiles, List<String> activeJvmArguments) {
    String missingArguments =
        String.join(
            " ",
            profiles.stream()
                .flatMap(
                    profile ->
                        profile
                            .javaLaunch()
                            .orElseThrow()
                            .missingArguments(activeJvmArguments)
                            .stream())
                .distinct()
                .toList());
    return new OptimizationDecision(
        "modeljars.performance-profile-launch",
        OptimizationStatus.DISABLED,
        "required JVM startup arguments are not active",
        Map.of("profiles", profileIds(profiles), "missing-jvm-arguments", missingArguments));
  }

  private static Map<String, String> mergeRecommendations(List<ModelPerformanceProfile> profiles) {
    Map<String, String> recommendations = new LinkedHashMap<>();
    for (ModelPerformanceProfile profile : profiles) {
      profile
          .recommendations()
          .forEach(
              (name, value) -> {
                String previous = recommendations.putIfAbsent(name, value);
                if (previous != null && !previous.equals(value)) {
                  throw new ModelJarException(
                      "Conflicting performance recommendations for "
                          + name
                          + ": "
                          + previous
                          + " and "
                          + value);
                }
              });
    }
    return Map.copyOf(recommendations);
  }

  private static OptimizationDecision profileSelectionDecision(
      List<ModelPerformanceProfile> safeProfiles,
      List<ModelPerformanceProfile> applicableProfiles,
      String backend) {
    if (applicableProfiles.isEmpty()) {
      return new OptimizationDecision(
          "modeljars.performance-profile",
          OptimizationStatus.DISABLED,
          safeProfiles.isEmpty()
              ? "no exact artifact, backend, and runtime profile matched"
              : "matching profiles require JVM startup arguments that are not active",
          Map.of("backend", backend));
    }
    return new OptimizationDecision(
        "modeljars.performance-profile",
        OptimizationStatus.ENABLED,
        "applied artifact-bound profiles with deterministic benchmark output",
        Map.of(
            "profiles",
            profileIds(applicableProfiles),
            "benchmarks",
            String.join(
                ",",
                applicableProfiles.stream()
                    .map(profile -> profile.evidence().benchmarkId())
                    .toList())));
  }

  private static String profileIds(List<ModelPerformanceProfile> profiles) {
    return String.join(",", profiles.stream().map(ModelPerformanceProfile::id).toList());
  }

  private static ModelJars classpathLoader() {
    ModelJarRegistry models = ModelJarRegistry.fromClasspath();
    ModelJarInstaller installer = new ModelJarInstaller(models);
    return new ModelJars(
        models,
        ModelRagQualificationRegistry.fromClasspath(),
        ModelPerformanceProfileRegistry.fromClasspath(),
        (descriptor, options) -> {
          Path artifact = cachePath(descriptor, options.cacheDirectory());
          return options.offline()
              ? installer.verifyCached(descriptor, artifact)
              : installer.install(descriptor, artifact);
        },
        ModelJars::loadBackend,
        () -> RuntimeFingerprint.capture().asEnvironment());
  }

  static Path cachePath(ModelJarDescriptor descriptor, Path cacheDirectory) {
    boolean multiFile = !descriptor.files().isEmpty();
    boolean supported =
        descriptor.format().equals("gguf")
            || descriptor.format().equals("cact")
            || (descriptor.format().equals("safetensors") && multiFile)
            || (descriptor.format().equals("onnx") && multiFile);
    if (!supported) {
      throw new ModelJarException(
          "Models backends cannot load ModelJar format " + descriptor.format());
    }
    return ModelJarCache.artifactPath(descriptor, cacheDirectory);
  }

  static InferenceBackend loadBackend(
      String backend, Path artifact, BackendConfiguration configuration) {
    return switch (backend) {
      case JAVA_BACKEND -> PureJavaBackend.loadAutomatic(artifact, configuration);
      case NATIVE_BACKEND -> RustFfmBackend.load(artifact, configuration);
      default -> throw new ModelJarException("Unsupported Models backend: " + backend);
    };
  }

  private static SharedPrefixInferenceBackend loadActivatedBackend(
      String backend,
      Path baseArtifact,
      Path adapterDirectory,
      BackendConfiguration configuration) {
    return switch (backend) {
      case JAVA_BACKEND ->
          PureJavaBackend.loadActivatedAdapter(baseArtifact, adapterDirectory, configuration);
      case NATIVE_BACKEND ->
          RustFfmBackend.loadActivatedAdapter(baseArtifact, adapterDirectory, configuration);
      default ->
          throw new ModelJarException(
              "Unsupported Models activated-composition backend: " + backend);
    };
  }

  /**
   * Switches the native projection kernel off for embedding. On by default.
   *
   * <p>Q8_0 is bit-identical between the two kernels. K-quants are not, so an index built on the
   * old path and queried on the new one shifts slightly; measured, no query changed its top result.
   * The published oracle-equivalence scores were recorded on the Vector API path and are being
   * re-run on this one.
   */
  public static final String NATIVE_EMBEDDING_KERNEL_PROPERTY = "modeljars.embedding.nativeKernel";

  /** Separated from the load so the switch is assertable without opening a model. */
  static boolean nativeEmbeddingKernelEnabled() {
    return !"false".equalsIgnoreCase(System.getProperty(NATIVE_EMBEDDING_KERNEL_PROPERTY, "true"));
  }

  /**
   * Opens the backend an embedding model runs on.
   *
   * <p>This went through {@code loadAutomatic}, whose provider discovery had been dead since {@code
   * backend-tornado} was removed, so every embedding projection ran with {@code
   * GgufBatchedMatrixKernel.none()}. Generation never had that problem: it sends native-qualified
   * models to {@code RustFfmBackend}, a branch embedding cannot reach.
   */
  static PureJavaBackend openEmbeddingBackend(Path artifact, BackendConfiguration configuration) {
    if (!nativeEmbeddingKernelEnabled()) {
      // Supplied explicitly: since Models 0.5.24 the kernel-less overload discovers the native
      // kernel itself, so calling it here would leave this switch with no effect.
      return PureJavaBackend.load(artifact, configuration, GgufBatchedMatrixKernel.none());
    }
    GgufBatchedMatrixKernel kernel = RustGgufBatchedMatrixKernel.openBundled();
    try {
      return PureJavaBackend.load(artifact, configuration, kernel);
    } catch (RuntimeException | LinkageError failure) {
      // The backend owns and closes the kernel once it has taken it; if the load threw, it never
      // did, and leaking a native handle to fall back quietly would be worse than the fallback.
      kernel.close();
      throw failure;
    }
  }

  private static EmbeddingBackend loadEmbeddingBackend(
      Path artifact,
      ModelEmbeddingQualificationRegistry.Entry qualification,
      BackendConfiguration configuration) {
    if (!JAVA_BACKEND.equals(qualification.backend())) {
      throw new ModelJarException(
          "Unsupported Models embedding backend: " + qualification.backend());
    }

    Pooling pooling =
        switch (qualification.pooling()) {
          case "last-token" -> Pooling.LAST_TOKEN;
          case "mean" -> Pooling.MEAN;
          case "cls" -> Pooling.CLS;
          default ->
              throw new ModelJarException(
                  "Unsupported qualified embedding pooling: " + qualification.pooling());
        };
    PureJavaBackend backend = openEmbeddingBackend(artifact, configuration);
    try {
      var builder = GgufEmbeddingBackend.builder(backend).normalize(qualification.normalized());
      if (!backend.supportsSequenceEmbedding()) {
        builder.pooling(pooling);
      }
      EmbeddingBackend embedding = builder.build();
      int loadedDimension = embedding.dimension();
      if (loadedDimension != qualification.embeddingDimension()) {
        throw new ModelJarException(
            "Qualified embedding dimension "
                + qualification.embeddingDimension()
                + " does not match loaded model dimension "
                + loadedDimension);
      }
      return embedding;
    } catch (RuntimeException | Error failure) {
      backend.close();
      throw failure;
    }
  }

  private static RerankingModel loadRerankingModel(
      Path artifact,
      ModelJarDescriptor descriptor,
      ModelRerankingQualificationRegistry.Entry qualification) {
    if (!JAVA_BACKEND.equals(qualification.backend())) {
      throw new ModelJarException(
          "Unsupported Models reranking backend: " + qualification.backend());
    }
    if ("gguf".equals(descriptor.format())) {
      return GgufRerankingModel.load(artifact);
    }
    if ("safetensors".equals(descriptor.format())
        && "deberta-v2".equals(descriptor.architecture())) {
      return SafetensorsRerankingModel.load(artifact.toAbsolutePath().normalize());
    }
    throw new ModelJarException(
        "Unsupported Models reranking format or architecture: "
            + descriptor.format()
            + "/"
            + descriptor.architecture());
  }

  private static TextToSpeechModel loadSpeechModel(
      Path artifact,
      ModelJarDescriptor descriptor,
      ModelSpeechQualificationRegistry.Entry qualification) {
    try {
      return switch (descriptor.architecture()) {
        case "soprano" ->
            switch (qualification.backend()) {
              case JAVA_BACKEND -> SopranoTextToSpeechModel.load(artifact);
              case NATIVE_BACKEND -> SopranoTextToSpeechModel.loadNative(artifact);
              default ->
                  throw new ModelJarException(
                      "Unsupported Models speech backend: " + qualification.backend());
            };
        case "paradee" -> {
          // The ONNX graph is the primary file; the publisher's config.json sits at the bundle
          // root beside it, and the phonemizer's dictionaries and fallback ship in models-audio.
          // The qualified route is the library default: the Java ONNX executor with its matrix
          // products, sines and erf on the bundled Rust kernels. Where a platform has no kernel
          // library, Models falls back to its pure-Java kernels and names the reason in the
          // model's diagnostics.
          if (!NATIVE_BACKEND.equals(qualification.backend())) {
            throw new ModelJarException(
                "Paradee is qualified on the Java ONNX executor with the bundled Rust kernels"
                    + " (rust-ffm); the qualification names "
                    + qualification.backend());
          }
          yield ParadeeTextToSpeechModel.load(
              speechBundleGraph(artifact, descriptor), artifact.resolve("config.json"));
        }
        default ->
            throw new ModelJarException(
                "Unsupported Models speech architecture: " + descriptor.architecture());
      };
    } catch (IOException failure) {
      throw new ModelJarException("Cannot open qualified speech artifact " + artifact, failure);
    }
  }

  /**
   * The graph file inside a multi-file speech bundle.
   *
   * <p>{@code install()} hands back the bundle root for a multi-file artifact -- the convention the
   * Safetensors models rely on -- not the primary file inside it, so both of a bundle's paths
   * resolve from the root it returns. Earlier code stripped the primary file's path components off
   * that root, which had never carried them, and looked for {@code config.json} two directories
   * above the bundle in the shared {@code cache/sha256} directory. Package-private so the
   * resolution is tested directly rather than only through a loader that stubs it out.
   *
   * @param artifact bundle root as returned by the installer
   * @param descriptor immutable model metadata
   * @return the declared primary file resolved inside the bundle
   */
  static Path speechBundleGraph(Path artifact, ModelJarDescriptor descriptor) {
    String primary =
        descriptor
            .primaryFile()
            .orElseThrow(
                () ->
                    new ModelJarException(
                        "A multi-file speech bundle needs a declared primary file: "
                            + descriptor.markerCoordinate()))
            .path();
    Path graph = artifact.resolve(primary).normalize();
    if (!graph.startsWith(artifact.normalize())) {
      throw new ModelJarException("Speech graph path escapes its bundle: " + primary);
    }
    return graph;
  }

  @FunctionalInterface
  interface ArtifactInstaller {
    Path install(ModelJarDescriptor descriptor, ModelLoadOptions options);
  }

  @FunctionalInterface
  interface BackendLoader {
    InferenceBackend load(String backend, Path artifact, BackendConfiguration configuration);
  }

  @FunctionalInterface
  interface ActivatedBackendLoader {
    SharedPrefixInferenceBackend load(
        String backend,
        Path baseArtifact,
        Path adapterDirectory,
        BackendConfiguration configuration);
  }

  @FunctionalInterface
  interface EmbeddingBackendLoader {
    EmbeddingBackend load(
        Path artifact,
        ModelEmbeddingQualificationRegistry.Entry qualification,
        BackendConfiguration configuration);
  }

  @FunctionalInterface
  interface RerankingModelLoader {
    RerankingModel load(
        Path artifact,
        ModelJarDescriptor descriptor,
        ModelRerankingQualificationRegistry.Entry qualification);
  }

  @FunctionalInterface
  interface SpeechModelLoader {
    TextToSpeechModel load(
        Path artifact,
        ModelJarDescriptor descriptor,
        ModelSpeechQualificationRegistry.Entry qualification);
  }
}
