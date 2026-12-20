import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.net.HttpURLConnection
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.HexFormat
import java.util.Properties
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.plugins.ExtensionAware
import org.gradle.api.plugins.JavaApplication
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.bundling.Zip
import org.gradle.external.javadoc.StandardJavadocDocletOptions
import org.gradle.plugins.signing.SigningExtension
import org.graalvm.buildtools.gradle.dsl.GraalVMExtension
import org.graalvm.buildtools.gradle.dsl.GraalVMReachabilityMetadataRepositoryExtension
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.NodeList

plugins {
    `java-library`
    `maven-publish`
    id("com.diffplug.spotless") version "6.25.0" apply false
    id("org.graalvm.buildtools.native") version "1.1.6" apply false
}

val MINIMUM_MODEL_ANSWER_RATE = 1.0 / 3.0
val MINIMUM_MODEL_ANSWER_CORRECT_RATE = 0.90
val PRODUCTION_RAG_POLICY_VERSION = "production-rag-model-contribution-v6"
val PUBLISHER_RAG_POLICY_VERSION = "production-rag-publisher-reference-v1"

// The artifacts reviewed for the publisher-reference policy, as (sha256, sizeBytes) by model id.
// The policy admits a comparator that is not a stock engine, so it is granted per artifact after
// review and never to a backend in general.
val PUBLISHER_RAG_REVIEWED_ARTIFACTS = mapOf(
    "prism_ml_ternary_bonsai_2_27b_gguf_ptq1_0" to Pair(
        "53107f530aa52eb00912263ab1ee29bd199261c87cd7b4ad4ca1318c1fe33ee3",
        5_946_648_928L,
    ),
    "hkust_aaron_edgerock_4b_gguf_q4_k_m" to Pair(
        "67c354bcb2abe0cba407fbfe8e7f7cc100dd44458b6fbdfee95ae22f3aaa2c6a",
        2_936_478_592L,
    ),
)
val PRODUCTION_TOOL_POLICY_VERSION = "needle2-tool-conformance-v2"

fun directPomDependencies(document: Document): NodeList =
    XPathFactory.newInstance().newXPath()
        .evaluate("/project/dependencies/dependency", document, XPathConstants.NODESET) as NodeList

fun isNormalizedRepositoryRelativePath(path: String): Boolean {
    if (
        path.isBlank() ||
            path.startsWith("/") ||
            path.contains('\\') ||
            path.contains('\u0000') ||
            Regex("^[A-Za-z]:($|/)").containsMatchIn(path)
    ) {
        return false
    }

    return path.split('/').all { segment ->
        segment.isNotEmpty() && segment != "." && segment != ".."
    }
}

fun positiveExactInt(
    value: Any?,
    description: String,
): Int {
    val number = value as? Number ?: error("$description must be a positive integer")
    val integer = number.toLong()
    require(
        integer in 1..Int.MAX_VALUE.toLong() && number.toDouble() == integer.toDouble(),
    ) {
        "$description must be a positive integer"
    }
    return integer.toInt()
}

val testCatalogReportPathValidation =
    tasks.register("testCatalogReportPathValidation") {
        group = "verification"
        description = "Tests portable repository-relative catalog report path validation."

        doLast {
            listOf(
                    "benchmark-results/report.json",
                    "benchmark-results/certified/rag/report.json",
                )
                .forEach { path ->
                    require(isNormalizedRepositoryRelativePath(path)) {
                        "Expected a valid repository-relative path: $path"
                    }
                }

            listOf(
                    "",
                    "/benchmark-results/report.json",
                    "C:/benchmark-results/report.json",
                    "../benchmark-results/report.json",
                    "benchmark-results/../report.json",
                    "benchmark-results/./report.json",
                    "benchmark-results//report.json",
                    "benchmark-results\\report.json",
                )
                .forEach { path ->
                    require(!isNormalizedRepositoryRelativePath(path)) {
                        "Expected an invalid repository-relative path: $path"
                    }
                }
        }
    }

val testCatalogIntegerValidation =
    tasks.register("testCatalogIntegerValidation") {
        group = "verification"
        description = "Tests strict positive integer parsing for catalog policy values."

        doLast {
            mapOf<Any, Int>(1 to 1, 256L to 256, 4_096.0 to 4_096).forEach { (value, expected) ->
                require(positiveExactInt(value, "test value") == expected)
            }
            listOf<Any?>(null, 0, -1, 256.5, Double.NaN, Double.POSITIVE_INFINITY, Long.MAX_VALUE)
                .forEach { value ->
                    require(
                        runCatching { positiveExactInt(value, "test value") }.isFailure,
                    ) {
                        "Expected strict positive integer parsing to reject $value"
                    }
                }
        }
    }

data class CatalogEntry(
    val id: String,
    val name: String,
    val description: String,
    val sourceId: String,
    val sourceUri: String,
    val downloadUri: String,
    val revision: String,
    val groupId: String,
    val artifactId: String,
    val markerVersion: String,
    val markerCoordinate: String,
    val modelVersion: String,
    val variant: String,
    val format: String,
    val architecture: String,
    val quantization: String,
    val packaging: String,
    val localPath: String?,
    val classpathResource: String?,
    val sha256: String,
    val sizeBytes: Long,
    val license: String,
    val licenseUri: String?,
    val vocabularySize: Int?,
    val topology: String?,
    val domains: List<String>,
    val catalogPublishedAt: String?,
    val dimensions: CatalogDimensions?,
    val capabilities: List<String>,
    val features: List<String>,
    val files: List<CatalogArtifactFile>,
    val backends: Map<String, Boolean>,
    val raw: Map<String, Any?>,
)

data class CatalogCompositionMember(
    val role: String,
    val modelId: String,
)

data class CatalogComposition(
    val id: String,
    val markerCoordinate: String,
    val sourceId: String,
    val sourceUri: String,
    val revision: String,
    val modelVersion: String,
    val variant: String,
    val format: String,
    val architecture: String,
    val quantization: String,
    val compositionSha256: String,
    val requiredWeightBytes: Long,
    val license: String,
    val name: String,
    val description: String,
    val domains: List<String>,
    val catalogPublishedAt: String,
    val capabilities: List<String>,
    val features: List<String>,
    val backends: Map<String, Boolean>,
    val members: List<CatalogCompositionMember>,
    val raw: Map<String, Any?>,
) {
    fun registryProperties(): String =
        buildString {
            val prefix = "model.$id."
            appendLine("${prefix}sourceId=${propertyValue(sourceId)}")
            appendLine("${prefix}markerCoordinate=$markerCoordinate")
            appendLine("${prefix}modelVersion=$modelVersion")
            appendLine("${prefix}variant=$variant")
            appendLine("${prefix}format=$format")
            appendLine("${prefix}architecture=$architecture")
            appendLine("${prefix}quantization=$quantization")
            appendLine("${prefix}sourceUri=$sourceUri")
            appendLine("${prefix}revision=$revision")
            appendLine("${prefix}sha256=$compositionSha256")
            appendLine("${prefix}sizeBytes=$requiredWeightBytes")
            appendLine("${prefix}license=$license")
            appendLine("${prefix}name=${propertyValue(name)}")
            appendLine("${prefix}description=${propertyValue(description)}")
            appendLine("${prefix}domains=${domains.joinToString(",")}")
            appendLine("${prefix}catalogPublishedAt=$catalogPublishedAt")
            appendLine("${prefix}capabilities=${capabilities.joinToString(",")}")
            // virtual-model is what marks this descriptor as something to resolve through its
            // members rather than download as one file. Without it the CLI treated every
            // composition as an ordinary model artifact and `pull` failed with "Marker has no
            // download URI", because a composition has no single file to fetch -- its weights are
            // its members'. Only test fixtures ever set it, so no published composition was
            // pullable.
            val compositionFeatures =
                features +
                    listOf("virtual-model") +
                    members.map { "composition-member:${it.modelId}" } +
                    members.map { "composition-role:${it.role}=${it.modelId}" }
            appendLine("${prefix}features=${compositionFeatures.joinToString(",")}")
            backends.toSortedMap().forEach { (backend, supported) ->
                appendLine("${prefix}backend.$backend=$supported")
            }
        }
}

data class CatalogArtifactFile(
    val path: String,
    val role: String,
    val sha256: String,
    val sizeBytes: Long,
) {
    fun properties(prefix: String, index: Int): List<String> {
        val filePrefix = "${prefix}file.${index.toString().padStart(3, '0')}."
        return listOf(
            "${filePrefix}path=${propertyValue(path)}",
            "${filePrefix}role=${propertyValue(role)}",
            "${filePrefix}sha256=$sha256",
            "${filePrefix}sizeBytes=$sizeBytes",
        )
    }
}

fun artifactBundleSha256(files: List<CatalogArtifactFile>): String {
    val identity =
        files
            .sortedBy(CatalogArtifactFile::path)
            .joinToString("") { file ->
                "${file.path}\t${file.sizeBytes}\t${file.sha256}\n"
            }
    return HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(StandardCharsets.UTF_8)),
    )
}

data class CatalogDimensions(
    val parameterCount: Long,
    val contextLength: Int,
    val embeddingLength: Int,
    val blockCount: Int,
    val attentionHeadCount: Int,
    val keyValueHeadCount: Int?,
    val feedForwardLength: Int?,
    val expertCount: Int?,
    val expertUsedCount: Int?,
    val keyLength: Int?,
    val valueLength: Int?,
    val attentionBlockCount: Int,
) {
    fun properties(prefix: String): List<String> =
        buildList {
            add("${prefix}dimension.parameterCount=$parameterCount")
            add("${prefix}dimension.contextLength=$contextLength")
            add("${prefix}dimension.embeddingLength=$embeddingLength")
            add("${prefix}dimension.blockCount=$blockCount")
            add("${prefix}dimension.attentionHeadCount=$attentionHeadCount")
            keyValueHeadCount?.let { add("${prefix}dimension.keyValueHeadCount=$it") }
            feedForwardLength?.let { add("${prefix}dimension.feedForwardLength=$it") }
            expertCount?.let { add("${prefix}dimension.expertCount=$it") }
            expertUsedCount?.let { add("${prefix}dimension.expertUsedCount=$it") }
            keyLength?.let { add("${prefix}dimension.keyLength=$it") }
            valueLength?.let { add("${prefix}dimension.valueLength=$it") }
            add("${prefix}dimension.attentionBlockCount=$attentionBlockCount")
        }
}

data class CatalogPerformanceEvidence(
    val benchmarkId: String,
    val measuredAt: String,
    val baseline: String,
    val candidate: String,
    val warmups: Int,
    val trials: Int,
    val generatedTokens: Int,
    val outputHashesMatch: Boolean,
    val baselineMetrics: Map<String, Double>,
    val candidateMetrics: Map<String, Double>,
    val controls: Map<String, String>,
)

data class CatalogJavaLaunchProfile(
    val runtime: String,
    val javaFeature: Int,
    val jvmArguments: List<String>,
)

data class CatalogPerformanceProfile(
    val id: String,
    val modelId: String,
    val markerCoordinate: String,
    val artifactSha256: String,
    val backend: String,
    val selector: Map<String, String>,
    val recommendations: Map<String, String>,
    val javaLaunch: CatalogJavaLaunchProfile?,
    val evidence: CatalogPerformanceEvidence,
    val raw: Map<String, Any?>,
)

data class CatalogQualificationEnvironment(
    val hostname: String,
    val osName: String,
    val osVersion: String,
    val architecture: String,
    val cpuModel: String,
    val availableProcessors: Int,
    val totalMemoryBytes: Long,
    val maxHeapBytes: Long,
    val javaVersion: String,
    val javaVendor: String,
    val vmName: String,
) {
    fun properties(prefix: String): List<String> =
        listOf(
            "${prefix}hostname=${propertyValue(hostname)}",
            "${prefix}osName=${propertyValue(osName)}",
            "${prefix}osVersion=${propertyValue(osVersion)}",
            "${prefix}architecture=${propertyValue(architecture)}",
            "${prefix}cpuModel=${propertyValue(cpuModel)}",
            "${prefix}availableProcessors=$availableProcessors",
            "${prefix}totalMemoryBytes=$totalMemoryBytes",
            "${prefix}maxHeapBytes=$maxHeapBytes",
            "${prefix}javaVersion=${propertyValue(javaVersion)}",
            "${prefix}javaVendor=${propertyValue(javaVendor)}",
            "${prefix}vmName=${propertyValue(vmName)}",
        )
}

data class CatalogRagQualification(
    val modelId: String,
    val modelsRevision: String?,
    val policyVersion: String?,
    val contextLength: Int?,
    val model: String,
    val backend: String,
    val backendVersion: String,
    val workload: String,
    val corpusSha256: String,
    val promptTemplate: String,
    val groundingPolicy: String,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val reportPath: String,
    val reportSha256: String,
    val performanceTier: String,
    val verdict: String,
    val qualified: Boolean,
    val attempts: Int,
    val p95RetrievalMillis: Double,
    val p95TtftMillis: Double,
    val p95TpotMillis: Double,
    val p95EndToEndMillis: Double,
    val p50PrefillTokensPerSecond: Double,
    val p50DecodeTokensPerSecond: Double,
    val peakRssBytes: Long,
    val correctAnswerRate: Double,
    val rawCorrectAnswerRate: Double,
    val abstentionAccuracy: Double,
    val modelAnswerRate: Double,
    val modelAnswerCorrectRate: Double,
    val extractiveFallbackRate: Double,
    val environment: CatalogQualificationEnvironment,
    val raw: Map<String, Any?>,
)

data class CatalogRagQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val targetQualifiedModels: Int,
    val qualifiedModels: Int,
    val rejectedModels: Int,
    val entries: List<CatalogRagQualification>,
    val raw: Map<String, Any?>,
)

data class CatalogToolQualification(
    val modelId: String,
    val model: String,
    val backend: String,
    val backendVersion: String,
    val workload: String,
    val promptTemplate: String,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val reportPath: String,
    val reportSha256: String,
    val verdict: String,
    val qualified: Boolean,
    val attempts: Int,
    val passed: Int,
    val structuredOutputRate: Double,
    val toolSelectionExactRate: Double,
    val schemaValidityRate: Double,
    val declaredArgumentsOnlyRate: Double,
    val expectedArgumentAccuracy: Double,
    val refusalAccuracy: Double,
    val p95EndToEndMillis: Double,
    val suiteSha256: String,
    val sourceRepository: String,
    val sourceRevision: String,
    val sourcePath: String,
    val environment: CatalogQualificationEnvironment,
    val raw: Map<String, Any?>,
)

data class CatalogToolQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val reportRevision: String,
    val qualifiedModels: Int,
    val rejectedModels: Int,
    val entries: List<CatalogToolQualification>,
    val raw: Map<String, Any?>,
)

data class CatalogEmbeddingQualification(
    val modelId: String,
    val qualified: Boolean,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val reportPath: String,
    val raw: Map<String, Any?>,
)

data class CatalogEmbeddingQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val entries: List<CatalogEmbeddingQualification>,
    val raw: Map<String, Any?>,
)

data class CatalogRerankingQualification(
    val modelId: String,
    val qualified: Boolean,
    val backend: String,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val artifactFiles: List<CatalogArtifactFile>,
    val artifactBundleSizeBytes: Long?,
    val artifactBundleSha256: String?,
    val reportPath: String,
    val raw: Map<String, Any?>,
)

data class CatalogRerankingQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val qualifiedModels: Int,
    val rejectedModels: Int,
    val entries: List<CatalogRerankingQualification>,
    val raw: Map<String, Any?>,
)

/** Same-weight schema classification evidence validated by the publication tool. */
data class CatalogClassificationQualification(
    val modelId: String,
    val qualified: Boolean,
    val raw: Map<String, Any?>,
    val properties: String,
) {
    fun siteMetadata(): Map<String, Any?> = raw + mapOf(
        "policyVersion" to "schema-classification-upstream-v2",
        "useCaseTier" to if (qualified) "SCHEMA_CLASSIFICATION" else "UNQUALIFIED",
        "reportUri" to raw.requiredString("report"),
        "cases" to (raw["cohortCases"] as Map<*, *>).values.sumOf { (it as Number).toInt() },
        "confidenceQualified" to false,
    )
}

data class CatalogClassificationQualifications(val entries: List<CatalogClassificationQualification>) {
    fun registryProperties(selected: List<CatalogClassificationQualification> = entries): String = buildString {
        appendLine("modeljars.classification.schemaVersion=2")
        appendLine("modeljars.classification.count=${selected.size}")
        selected.forEachIndexed { index, entry ->
            entry.properties.lineSequence().filter { it.startsWith("classification.0.") }.forEach {
                appendLine("classification.$index." + it.removePrefix("classification.0."))
            }
        }
    }
}

/** Paired image-question evidence validated by the publication tool. */
data class CatalogVisionQualification(
    val modelId: String,
    val publishable: Boolean,
    val raw: Map<String, Any?>,
    val properties: String,
) {
    fun siteMetadata(): Map<String, Any?> = raw + mapOf(
        "policyVersion" to "llava-vqa-v1",
        "qualified" to publishable,
        "backendQualified" to raw["qualified"],
        "useCaseTier" to if (publishable) "IMAGE_QUESTION_ANSWERING" else "UNQUALIFIED",
        "reportUri" to raw.requiredString("report"),
        "cases" to (raw["datasets"] as Map<*, *>).values.sumOf { ((it as Map<*, *>)["cases"] as Number).toInt() },
        "confidenceQualified" to false,
    )
}

data class CatalogVisionQualifications(val entries: List<CatalogVisionQualification>) {
    fun registryProperties(selected: List<CatalogVisionQualification> = entries): String = buildString {
        appendLine("modeljars.vision.schemaVersion=1")
        appendLine("modeljars.vision.count=${selected.size}")
        selected.forEachIndexed { index, entry ->
            entry.properties.lineSequence().filter { it.startsWith("vision.0.") }.forEach {
                appendLine("vision.$index." + it.removePrefix("vision.0."))
            }
        }
    }
}

/**
 * One typed-decision verdict as the catalog records it.
 *
 * Deliberately NOT modelled on the RAG shape. A decision model has no retrieval, no streamed
 * tokens and no abstention in its interface, so p95RetrievalMillis, p95TtftMillis, p95TpotMillis,
 * correctAnswerRate, abstentionAccuracy and modelAnswerRate have no meaning for it. What it has is
 * an accuracy over labelled decisions, the chance floor that makes that accuracy interpretable, and
 * a tier saying how far its published confidence travels.
 */
data class CatalogDecisionQualification(
    val modelId: String,
    val tier: String,
    val backend: String,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val cohort: String,
    val cases: Int,
    val chanceAccuracy: Double,
    val accuracy: Double,
    val calibrationError: Double,
    val uncalibratedBucketsExercised: Int,
    val reportPath: String,
    val reportSha256: String,
    val raw: Map<String, Any?>,
) {
    /** The only tier whose published probability a caller may threshold. */
    val exportsConfidenceQuality: Boolean
        get() = tier == "CALIBRATED_DECISION"

    /**
     * Whether the model goes in the catalog at all.
     *
     * Mirrors `DecisionUseCaseTier.publishable()` in models: the weaker tier still publishes, it
     * just does not export a confidence quality. Only UNQUALIFIED is withheld. The parse block
     * rejects any other tier string, so this is a two-way check rather than a default.
     */
    val publishable: Boolean
        get() = tier == "CALIBRATED_DECISION" || tier == "RANKED_DECISION"
}

data class CatalogDecisionQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val entries: List<CatalogDecisionQualification>,
    val raw: Map<String, Any?>,
)

data class CatalogSpeechQualification(
    val modelId: String,
    val model: String,
    val backend: String,
    val backendVersion: String,
    val workload: String,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val reportPath: String,
    val reportSha256: String,
    val qualified: Boolean,
    val oracleBackend: String,
    val oracleVersion: String,
    val probes: Int,
    val minimumPcmCosine: Double,
    val minimumSignalToDifferenceDb: Double,
    val sampleRate: Int,
    val channels: Int,
    val streaming: Boolean,
    val firstAudioBeforeCompletion: Boolean,
    val trials: Int,
    val p95RealTimeFactor: Double,
    val p95TimeToFirstAudioMillis: Double,
    val peakRssBytes: Long,
    val raw: Map<String, Any?>,
)

data class CatalogSpeechQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val qualifiedModels: Int,
    val rejectedModels: Int,
    val entries: List<CatalogSpeechQualification>,
    val raw: Map<String, Any?>,
)

data class CatalogComponentQualification(
    val modelId: String,
    val baseModelId: String,
    val baseArtifactSha256: String,
    val baseArtifactSizeBytes: Long,
    val artifactSha256: String,
    val artifactSizeBytes: Long,
    val artifactFiles: List<CatalogArtifactFile>,
    val artifactBundleSizeBytes: Long,
    val artifactBundleSha256: String,
    val minimumSharedPrefixTokens: Int,
    val reportUri: String,
    val reportSha256: String,
    val qualified: Boolean,
    val specialistKind: String,
    val backend: String,
    val raw: Map<String, Any?>,
)

data class CatalogComponentQualifications(
    val generatedAt: String,
    val policyVersion: String,
    val modelsRevision: String,
    val evidenceRevision: String,
    val qualifiedModels: Int,
    val rejectedModels: Int,
    val entries: List<CatalogComponentQualification>,
    val raw: Map<String, Any?>,
)

fun Map<String, Any?>.requiredString(name: String): String =
    (this[name] as? String)?.takeIf { it.isNotBlank() }
        ?: error("Catalog field '$name' must be a non-blank string")

fun Map<String, Any?>.optionalString(name: String): String? =
    (this[name] as? String)?.takeIf { it.isNotBlank() }

fun Any?.stringKeyMap(context: String): Map<String, Any?> {
    val values = this as? Map<*, *> ?: error("$context must be an object")
    return values.entries.associate { (key, value) ->
        (key as? String ?: error("$context keys must be strings")) to value
    }
}

fun Any?.stringMap(context: String): Map<String, String> =
    stringKeyMap(context).mapValues { (key, value) ->
        value as? String ?: error("$context.$key must be a string")
    }

fun Any?.doubleMap(context: String): Map<String, Double> =
    stringKeyMap(context).mapValues { (key, value) ->
        (value as? Number)?.toDouble() ?: error("$context.$key must be a number")
    }

fun Any?.stringList(context: String): List<String> =
    (this as? List<*>)?.mapIndexed { index, value ->
        (value as? String)?.takeIf { it.isNotBlank() }
            ?: error("$context[$index] must be a non-blank string")
    } ?: error("$context must be an array")

fun taskSuffix(id: String): String =
    id.split('_').joinToString("") { part ->
        part.replaceFirstChar { character -> character.uppercase() }
    }

fun markerReferenceClassName(id: String): String =
    id.split('_').joinToString("_") { part ->
        part.replaceFirstChar { character -> character.uppercase() }
    }

fun propertyValue(value: String): String {
    val escaped = value.replace("\\", "\\\\").replace("\n", "\\n").replace("\r", "\\r")
    return if (escaped.startsWith(" ")) "\\$escaped" else escaped
}

fun emptyToolQualificationRegistryProperties(): String =
    """
    modeljars.toolQualifications.schemaVersion=1
    modeljars.toolQualifications.generatedAt=1970-01-01T00:00:00Z
    modeljars.toolQualifications.policyVersion=none
    modeljars.toolQualifications.modelsRevision=0000000000000000000000000000000000000000
    modeljars.toolQualifications.qualifiedModels=0
    modeljars.toolQualifications.rejectedModels=0
    """.trimIndent() + "\n"

fun emptySpeechQualificationRegistryProperties(): String =
    """
    modeljars.speechQualifications.schemaVersion=1
    modeljars.speechQualifications.generatedAt=1970-01-01T00:00:00Z
    modeljars.speechQualifications.policyVersion=none
    modeljars.speechQualifications.modelsRevision=0000000000000000000000000000000000000000
    """.trimIndent() + "\n"

fun CatalogPerformanceProfile.registryProperties(): String =
    buildString {
        val prefix = "profile.$id."
        appendLine("${prefix}modelAlias=$modelId")
        appendLine("${prefix}markerCoordinate=${propertyValue(markerCoordinate)}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}backend=$backend")
        selector.toSortedMap().forEach { (name, value) ->
            appendLine("${prefix}selector.$name=${propertyValue(value)}")
        }
        recommendations.toSortedMap().forEach { (name, value) ->
            appendLine("${prefix}recommendation.$name=${propertyValue(value)}")
        }
        javaLaunch?.let { launch ->
            appendLine("${prefix}launch.runtime=${propertyValue(launch.runtime)}")
            appendLine("${prefix}launch.javaFeature=${launch.javaFeature}")
            launch.jvmArguments.forEachIndexed { index, argument ->
                appendLine(
                    "${prefix}launch.jvmArgument.${index.toString().padStart(3, '0')}=" +
                        propertyValue(argument),
                )
            }
        }
        val evidencePrefix = "${prefix}evidence."
        appendLine("${evidencePrefix}benchmarkId=${propertyValue(evidence.benchmarkId)}")
        appendLine("${evidencePrefix}measuredAt=${evidence.measuredAt}")
        appendLine("${evidencePrefix}baseline=${propertyValue(evidence.baseline)}")
        appendLine("${evidencePrefix}candidate=${propertyValue(evidence.candidate)}")
        appendLine("${evidencePrefix}warmups=${evidence.warmups}")
        appendLine("${evidencePrefix}trials=${evidence.trials}")
        appendLine("${evidencePrefix}generatedTokens=${evidence.generatedTokens}")
        appendLine("${evidencePrefix}outputHashesMatch=${evidence.outputHashesMatch}")
        evidence.baselineMetrics.toSortedMap().forEach { (name, value) ->
            appendLine("${evidencePrefix}baseline.metric.$name=$value")
        }
        evidence.candidateMetrics.toSortedMap().forEach { (name, value) ->
            appendLine("${evidencePrefix}candidate.metric.$name=$value")
        }
        evidence.controls.toSortedMap().forEach { (name, value) ->
            appendLine("${evidencePrefix}control.$name=${propertyValue(value)}")
        }
    }

fun CatalogRagQualification.registryProperties(fallbackRevision: String): String =
    buildString {
        val evidenceRevision = modelsRevision ?: fallbackRevision
        val prefix = "qualification.$modelId."
        policyVersion?.let { appendLine("${prefix}policyVersion=${propertyValue(it)}") }
        contextLength?.let { appendLine("${prefix}contextLength=$it") }
        appendLine("${prefix}model=${propertyValue(model)}")
        appendLine("${prefix}backend=${propertyValue(backend)}")
        appendLine("${prefix}backendVersion=${propertyValue(backendVersion)}")
        appendLine("${prefix}workload=${propertyValue(workload)}")
        appendLine("${prefix}corpusSha256=$corpusSha256")
        appendLine("${prefix}promptTemplate=${propertyValue(promptTemplate)}")
        appendLine("${prefix}groundingPolicy=${propertyValue(groundingPolicy)}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}artifactSizeBytes=$artifactSizeBytes")
        appendLine("${prefix}reportPath=${propertyValue(reportPath)}")
        appendLine(
            "${prefix}reportUri=" +
                propertyValue(
                    "https://github.com/integrallis/models/blob/$evidenceRevision/$reportPath",
                ),
        )
        appendLine("${prefix}reportSha256=$reportSha256")
        appendLine("${prefix}performanceTier=$performanceTier")
        appendLine("${prefix}verdict=$verdict")
        appendLine("${prefix}qualified=$qualified")
        appendLine("${prefix}attempts=$attempts")
        appendLine("${prefix}p95RetrievalMillis=$p95RetrievalMillis")
        appendLine("${prefix}p95TtftMillis=$p95TtftMillis")
        appendLine("${prefix}p95TpotMillis=$p95TpotMillis")
        appendLine("${prefix}p95EndToEndMillis=$p95EndToEndMillis")
        appendLine("${prefix}p50PrefillTokensPerSecond=$p50PrefillTokensPerSecond")
        appendLine("${prefix}p50DecodeTokensPerSecond=$p50DecodeTokensPerSecond")
        appendLine("${prefix}peakRssBytes=$peakRssBytes")
        appendLine("${prefix}correctAnswerRate=$correctAnswerRate")
        appendLine("${prefix}rawCorrectAnswerRate=$rawCorrectAnswerRate")
        appendLine("${prefix}abstentionAccuracy=$abstentionAccuracy")
        appendLine("${prefix}modelAnswerRate=$modelAnswerRate")
        appendLine("${prefix}modelAnswerCorrectRate=$modelAnswerCorrectRate")
        appendLine("${prefix}extractiveFallbackRate=$extractiveFallbackRate")
        environment.properties("${prefix}environment.").forEach(::appendLine)
    }

fun CatalogRagQualification.siteMetadata(
    qualifications: CatalogRagQualifications,
): Map<String, Any?> =
    raw +
        ("reportUri" to
            "https://github.com/integrallis/models/blob/" +
            "${modelsRevision ?: qualifications.modelsRevision}/$reportPath") +
        ("modelsRevision" to (modelsRevision ?: qualifications.modelsRevision)) +
        ("policyVersion" to (policyVersion ?: qualifications.policyVersion)) +
        ("useCaseTier" to
            when {
                !qualified -> "UNQUALIFIED"
                rawCorrectAnswerRate >= 0.9 && modelAnswerRate >= 0.9 ->
                    "GENERATIVE_RAG"
                else -> "GUARDED_RAG"
            })

fun CatalogToolQualification.registryProperties(
    qualifications: CatalogToolQualifications,
): String =
    buildString {
        val prefix = "toolQualification.$modelId."
        appendLine("${prefix}model=${propertyValue(model)}")
        appendLine("${prefix}backend=${propertyValue(backend)}")
        appendLine("${prefix}backendVersion=${propertyValue(backendVersion)}")
        appendLine("${prefix}workload=${propertyValue(workload)}")
        appendLine("${prefix}promptTemplate=${propertyValue(promptTemplate)}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}artifactSizeBytes=$artifactSizeBytes")
        appendLine("${prefix}reportPath=${propertyValue(reportPath)}")
        appendLine(
            "${prefix}reportUri=" +
                propertyValue(
                    "https://github.com/integrallis/models/blob/" +
                        "${qualifications.reportRevision}/$reportPath",
                ),
        )
        appendLine("${prefix}reportSha256=$reportSha256")
        appendLine("${prefix}verdict=$verdict")
        appendLine("${prefix}qualified=$qualified")
        appendLine("${prefix}attempts=$attempts")
        appendLine("${prefix}passed=$passed")
        appendLine("${prefix}structuredOutputRate=$structuredOutputRate")
        appendLine("${prefix}toolSelectionExactRate=$toolSelectionExactRate")
        appendLine("${prefix}schemaValidityRate=$schemaValidityRate")
        appendLine("${prefix}declaredArgumentsOnlyRate=$declaredArgumentsOnlyRate")
        appendLine("${prefix}expectedArgumentAccuracy=$expectedArgumentAccuracy")
        appendLine("${prefix}refusalAccuracy=$refusalAccuracy")
        appendLine("${prefix}p95EndToEndMillis=$p95EndToEndMillis")
        appendLine("${prefix}suiteSha256=$suiteSha256")
        appendLine("${prefix}sourceRepository=${propertyValue(sourceRepository)}")
        appendLine("${prefix}sourceRevision=$sourceRevision")
        appendLine("${prefix}sourcePath=${propertyValue(sourcePath)}")
        environment.properties("${prefix}environment.").forEach(::appendLine)
    }

fun CatalogToolQualifications.registryProperties(
    entries: List<CatalogToolQualification> = this.entries,
): String {
    val qualifications = this
    return buildString {
        appendLine("modeljars.toolQualifications.schemaVersion=1")
        appendLine("modeljars.toolQualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.toolQualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.toolQualifications.modelsRevision=$modelsRevision")
        appendLine(
            "modeljars.toolQualifications.qualifiedModels=" +
                entries.count(CatalogToolQualification::qualified),
        )
        appendLine(
            "modeljars.toolQualifications.rejectedModels=" +
                entries.count { !it.qualified },
        )
        entries.forEach { append(it.registryProperties(qualifications)) }
    }
}

fun CatalogToolQualification.siteMetadata(
    qualifications: CatalogToolQualifications,
): Map<String, Any?> =
    raw +
        mapOf(
            "workload" to workload,
            "promptTemplate" to promptTemplate,
            "verdict" to verdict,
            "qualified" to qualified,
            "attempts" to attempts,
            "passed" to passed,
            "structuredOutputRate" to structuredOutputRate,
            "toolSelectionExactRate" to toolSelectionExactRate,
            "schemaValidityRate" to schemaValidityRate,
            "declaredArgumentsOnlyRate" to declaredArgumentsOnlyRate,
            "expectedArgumentAccuracy" to expectedArgumentAccuracy,
            "refusalAccuracy" to refusalAccuracy,
            "p95EndToEndMillis" to p95EndToEndMillis,
        ) +
        ("reportUri" to
            "https://github.com/integrallis/models/blob/" +
            "${qualifications.reportRevision}/$reportPath") +
        ("modelsRevision" to qualifications.modelsRevision) +
        ("policyVersion" to qualifications.policyVersion) +
        ("useCaseTier" to if (qualified) "TOOL_CALLING" else "UNQUALIFIED")

fun CatalogEmbeddingQualification.registryProperties(): String =
    buildString {
        val prefix = "embeddingQualification.$modelId."
        appendLine("${prefix}model=${propertyValue(raw.requiredString("model"))}")
        appendLine("${prefix}backend=${propertyValue(raw.requiredString("backend"))}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}qualified=$qualified")
        appendLine("${prefix}probes=${(raw["probes"] as Number).toInt()}")
        appendLine(
            "${prefix}embeddingDimension=${(raw["embeddingDimension"] as Number).toInt()}",
        )
        appendLine("${prefix}pooling=${propertyValue(raw.requiredString("pooling"))}")
        appendLine("${prefix}normalized=${raw["normalized"] as Boolean}")
        appendLine(
            "${prefix}oracleBackend=${propertyValue(raw.requiredString("oracleBackend"))}",
        )
        appendLine(
            "${prefix}oracleVersion=${propertyValue(raw.requiredString("oracleVersion"))}",
        )
        appendLine(
            "${prefix}minimumOracleCosine=${(raw["minimumOracleCosine"] as Number).toDouble()}",
        )
    }

fun CatalogEmbeddingQualifications.registryProperties(
    entries: List<CatalogEmbeddingQualification> = this.entries,
): String =
    buildString {
        appendLine("modeljars.embeddingQualifications.schemaVersion=1")
        appendLine("modeljars.embeddingQualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.embeddingQualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.embeddingQualifications.modelsRevision=$modelsRevision")
        entries.forEach { append(it.registryProperties()) }
    }

fun CatalogEmbeddingQualification.siteMetadata(
    qualifications: CatalogEmbeddingQualifications,
): Map<String, Any?> =
    raw +
        ("reportUri" to
            "https://github.com/integrallis/models/blob/" +
            "${qualifications.modelsRevision}/$reportPath") +
        ("modelsRevision" to qualifications.modelsRevision) +
        ("policyVersion" to qualifications.policyVersion) +
        ("useCaseTier" to if (qualified) "SEMANTIC_SEARCH" else "UNQUALIFIED")

fun CatalogDecisionQualification.registryProperties(): String =
    buildString {
        val prefix = "decisionQualification.$modelId."
        appendLine("${prefix}model=${propertyValue(raw.requiredString("model"))}")
        appendLine("${prefix}backend=${propertyValue(backend)}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}tier=${propertyValue(tier)}")
        appendLine("${prefix}cohort=${propertyValue(cohort)}")
        appendLine("${prefix}cases=$cases")
        appendLine("${prefix}chanceAccuracy=$chanceAccuracy")
        appendLine("${prefix}accuracy=$accuracy")
        // NaN is written literally. A cohort where every answer declared itself uncalibrated has no
        // calibration to report, and omitting the key would let a reader default it to zero, which
        // reads as perfect calibration.
        appendLine("${prefix}calibrationError=$calibrationError")
        appendLine(
            "${prefix}uncalibratedBucketsExercised=$uncalibratedBucketsExercised",
        )
    }

fun CatalogDecisionQualifications.registryProperties(
    entries: List<CatalogDecisionQualification> = this.entries,
): String =
    buildString {
        appendLine("modeljars.decisionQualifications.schemaVersion=1")
        appendLine("modeljars.decisionQualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.decisionQualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.decisionQualifications.modelsRevision=$modelsRevision")
        entries.forEach { append(it.registryProperties()) }
    }

fun CatalogDecisionQualification.siteMetadata(
    qualifications: CatalogDecisionQualifications,
): Map<String, Any?> =
    raw +
        ("reportUri" to
            "https://github.com/integrallis/models/blob/" +
            "${qualifications.modelsRevision}/$reportPath") +
        ("modelsRevision" to qualifications.modelsRevision) +
        ("exportsConfidenceQuality" to exportsConfidenceQuality) +
        // Said explicitly on the site, because a reader seeing a tier without this would have to
        // know the policy to tell whether the number beside it is trustworthy.
        ("confidenceCaveat" to
            if (exportsConfidenceQuality) {
                "Calibrated on this cohort; the published probability may be thresholded."
            } else {
                "Accurate, but the published probability is not a fitted probability in this " +
                    "regime: rank with it, do not threshold it."
            })

fun CatalogRerankingQualification.registryProperties(): String =
    buildString {
        val prefix = "rerankingQualification.$modelId."
        val maximumReferenceLogitDelta =
            (raw["maximumReferenceLogitDelta"] ?: raw["maximumOnnxLogitDelta"]) as Number
        val primaryReferenceKind = raw.optionalString("primaryReferenceKind")
        val referenceBackends = raw["oracleBackends"]?.stringMap("oracleBackends for $modelId")
        val maximumSameArtifactReferenceLogitDelta =
            (raw["maximumSameArtifactReferenceLogitDelta"]
                    ?: raw["maximumSameArtifactOracleLogitDelta"])
                as? Number
        appendLine("${prefix}model=${propertyValue(raw.requiredString("model"))}")
        appendLine("${prefix}backend=${propertyValue(backend)}")
        appendLine(
            "${prefix}backendVersion=${propertyValue(raw.requiredString("backendVersion"))}",
        )
        appendLine("${prefix}workload=${propertyValue(raw.requiredString("workload"))}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}artifactSizeBytes=$artifactSizeBytes")
        artifactBundleSha256?.let { appendLine("${prefix}artifactBundleSha256=$it") }
        artifactBundleSizeBytes?.let { appendLine("${prefix}artifactBundleSizeBytes=$it") }
        if (artifactFiles.isNotEmpty()) {
            appendLine("${prefix}artifactFile.count=${artifactFiles.size}")
            artifactFiles.forEachIndexed { index, file ->
                val filePrefix = "${prefix}artifactFile.${index.toString().padStart(3, '0')}."
                appendLine("${filePrefix}path=${propertyValue(file.path)}")
                appendLine("${filePrefix}role=${propertyValue(file.role)}")
                appendLine("${filePrefix}sha256=${file.sha256}")
                appendLine("${filePrefix}sizeBytes=${file.sizeBytes}")
            }
        }
        appendLine("${prefix}report=${propertyValue(reportPath)}")
        appendLine(
            "${prefix}reportSha256=${raw.requiredString("reportSha256")}",
        )
        appendLine("${prefix}qualified=$qualified")
        appendLine("${prefix}pairs=${(raw["pairs"] as Number).toInt()}")
        primaryReferenceKind?.let {
            appendLine("${prefix}primaryReferenceKind=${propertyValue(it)}")
        }
        referenceBackends?.toSortedMap()?.forEach { (name, backend) ->
            appendLine("${prefix}referenceBackend.$name=${propertyValue(backend)}")
        }
        appendLine(
            "${prefix}maximumReferenceLogitDelta=" + maximumReferenceLogitDelta.toDouble(),
        )
        maximumSameArtifactReferenceLogitDelta?.let {
            appendLine("${prefix}maximumSameArtifactReferenceLogitDelta=${it.toDouble()}")
        }
        appendLine("${prefix}topKOrderExact=${raw["topKOrderExact"] as Boolean}")
        appendLine(
            "${prefix}medianColdLoadMillis=" +
                (raw["medianColdLoadMillis"] as Number).toDouble(),
        )
        appendLine(
            "${prefix}maximumPairP95Millis=" +
                (raw["maximumPairP95Millis"] as Number).toDouble(),
        )
        appendLine(
            "${prefix}maximumBatchP95Millis=" +
                (raw["maximumBatchP95Millis"] as Number).toDouble(),
        )
        appendLine(
            "${prefix}medianBatchDocumentsPerSecond=" +
                (raw["medianBatchDocumentsPerSecond"] as Number).toDouble(),
        )
    }

fun CatalogRerankingQualifications.registryProperties(
    entries: List<CatalogRerankingQualification> = this.entries,
): String =
    buildString {
        appendLine("modeljars.rerankingQualifications.schemaVersion=1")
        appendLine("modeljars.rerankingQualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.rerankingQualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.rerankingQualifications.modelsRevision=$modelsRevision")
        entries.forEach { append(it.registryProperties()) }
    }

fun CatalogRerankingQualification.siteMetadata(
    qualifications: CatalogRerankingQualifications,
): Map<String, Any?> =
    raw +
        ("reportUri" to
            "https://github.com/integrallis/models/blob/" +
            "${qualifications.modelsRevision}/$reportPath") +
        ("modelsRevision" to qualifications.modelsRevision) +
        ("policyVersion" to qualifications.policyVersion) +
        ("useCaseTier" to if (qualified) "SECOND_STAGE_RERANKING" else "UNQUALIFIED")

fun CatalogSpeechQualification.registryProperties(): String =
    buildString {
        val prefix = "speechQualification.$modelId."
        appendLine("${prefix}model=${propertyValue(model)}")
        appendLine("${prefix}backend=${propertyValue(backend)}")
        appendLine("${prefix}backendVersion=${propertyValue(backendVersion)}")
        appendLine("${prefix}workload=${propertyValue(workload)}")
        appendLine("${prefix}artifactSha256=$artifactSha256")
        appendLine("${prefix}artifactSizeBytes=$artifactSizeBytes")
        appendLine("${prefix}report=${propertyValue(reportPath)}")
        appendLine("${prefix}reportSha256=$reportSha256")
        appendLine("${prefix}qualified=$qualified")
        appendLine("${prefix}oracleBackend=${propertyValue(oracleBackend)}")
        appendLine("${prefix}oracleVersion=${propertyValue(oracleVersion)}")
        appendLine("${prefix}probes=$probes")
        appendLine("${prefix}minimumPcmCosine=$minimumPcmCosine")
        appendLine("${prefix}minimumSignalToDifferenceDb=$minimumSignalToDifferenceDb")
        appendLine("${prefix}sampleRate=$sampleRate")
        appendLine("${prefix}channels=$channels")
        appendLine("${prefix}streaming=$streaming")
        appendLine("${prefix}firstAudioBeforeCompletion=$firstAudioBeforeCompletion")
        appendLine("${prefix}trials=$trials")
        appendLine("${prefix}p95RealTimeFactor=$p95RealTimeFactor")
        appendLine("${prefix}p95TimeToFirstAudioMillis=$p95TimeToFirstAudioMillis")
        appendLine("${prefix}peakRssBytes=$peakRssBytes")
    }

fun CatalogSpeechQualifications.registryProperties(
    entries: List<CatalogSpeechQualification> = this.entries,
): String =
    buildString {
        appendLine("modeljars.speechQualifications.schemaVersion=1")
        appendLine("modeljars.speechQualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.speechQualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.speechQualifications.modelsRevision=$modelsRevision")
        entries.forEach { append(it.registryProperties()) }
    }

fun CatalogSpeechQualification.siteMetadata(
    qualifications: CatalogSpeechQualifications,
): Map<String, Any?> =
    raw +
        ("reportUri" to
            "https://github.com/integrallis/models/blob/" +
            "${qualifications.modelsRevision}/$reportPath") +
        ("modelsRevision" to qualifications.modelsRevision) +
        ("policyVersion" to qualifications.policyVersion) +
        ("useCaseTier" to if (qualified) "TEXT_TO_SPEECH" else "UNQUALIFIED")

fun CatalogRagQualifications.registryProperties(
    entries: List<CatalogRagQualification> = this.entries,
): String =
    buildString {
        appendLine("modeljars.qualifications.schemaVersion=1")
        appendLine("modeljars.qualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.qualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.qualifications.modelsRevision=$modelsRevision")
        appendLine("modeljars.qualifications.targetQualifiedModels=$targetQualifiedModels")
        appendLine(
            "modeljars.qualifications.qualifiedModels=" +
                entries.count(CatalogRagQualification::qualified),
        )
        appendLine(
            "modeljars.qualifications.rejectedModels=" +
                entries.count { !it.qualified },
        )
        entries.forEach { entry ->
            appendLine(entry.registryProperties(modelsRevision).trimEnd())
        }
    }

fun performanceRegistryProperties(profiles: List<CatalogPerformanceProfile>): String =
    buildString {
        appendLine("modeljars.performance.schemaVersion=1")
        profiles.forEach { profile ->
            appendLine(profile.registryProperties().trimEnd())
        }
    }

fun CatalogEntry.registryProperties(): String =
    buildString {
        val prefix = "model.$id."
        appendLine("${prefix}sourceId=$sourceId")
        appendLine("${prefix}markerCoordinate=$markerCoordinate")
        appendLine("${prefix}modelVersion=$modelVersion")
        appendLine("${prefix}variant=$variant")
        appendLine("${prefix}format=$format")
        appendLine("${prefix}architecture=$architecture")
        appendLine("${prefix}quantization=$quantization")
        localPath?.let { appendLine("${prefix}path=$it") }
        classpathResource?.let { appendLine("${prefix}classpathResource=$it") }
        appendLine("${prefix}sourceUri=$sourceUri")
        appendLine("${prefix}downloadUri=$downloadUri")
        appendLine("${prefix}revision=$revision")
        appendLine("${prefix}sha256=$sha256")
        appendLine("${prefix}sizeBytes=$sizeBytes")
        appendLine("${prefix}license=$license")
        licenseUri?.let { appendLine("${prefix}licenseUri=$it") }
        appendLine("${prefix}name=$name")
        appendLine("${prefix}description=$description")
        appendLine("${prefix}domains=${domains.joinToString(",")}")
        catalogPublishedAt?.let { appendLine("${prefix}catalogPublishedAt=$it") }
        dimensions?.properties(prefix)?.forEach(::appendLine)
        appendLine("${prefix}capabilities=${capabilities.joinToString(",")}")
        appendLine("${prefix}features=${features.joinToString(",")}")
        if (files.isNotEmpty()) {
            appendLine("${prefix}file.count=${files.size}")
            files.forEachIndexed { index, file ->
                file.properties(prefix, index).forEach(::appendLine)
            }
        }
        backends.toSortedMap().forEach { (backend, supported) ->
            appendLine("${prefix}backend.$backend=$supported")
        }
    }

fun CatalogComponentQualifications.registryProperties(
    entries: List<CatalogComponentQualification> = this.entries,
): String =
    buildString {
        appendLine("modeljars.componentQualifications.schemaVersion=1")
        appendLine("modeljars.componentQualifications.generatedAt=$generatedAt")
        appendLine(
            "modeljars.componentQualifications.policyVersion=${propertyValue(policyVersion)}",
        )
        appendLine("modeljars.componentQualifications.modelsRevision=$modelsRevision")
        appendLine("modeljars.componentQualifications.evidenceRevision=$evidenceRevision")
        appendLine(
            "modeljars.componentQualifications.qualifiedModels=" +
                entries.count(CatalogComponentQualification::qualified),
        )
        appendLine(
            "modeljars.componentQualifications.rejectedModels=" +
                entries.count { !it.qualified },
        )
        entries.forEach { entry ->
            val prefix = "componentQualification.${entry.modelId}."
            appendLine("${prefix}baseModelId=${propertyValue(entry.baseModelId)}")
            appendLine("${prefix}baseArtifactSha256=${entry.baseArtifactSha256}")
            appendLine("${prefix}baseArtifactSizeBytes=${entry.baseArtifactSizeBytes}")
            appendLine("${prefix}artifactSha256=${entry.artifactSha256}")
            appendLine("${prefix}artifactSizeBytes=${entry.artifactSizeBytes}")
            appendLine("${prefix}artifactBundleSizeBytes=${entry.artifactBundleSizeBytes}")
            appendLine("${prefix}artifactBundleSha256=${entry.artifactBundleSha256}")
            appendLine("${prefix}minimumSharedPrefixTokens=${entry.minimumSharedPrefixTokens}")
            appendLine("${prefix}reportUri=${propertyValue(entry.reportUri)}")
            appendLine("${prefix}reportSha256=${entry.reportSha256}")
            appendLine("${prefix}qualified=${entry.qualified}")
            appendLine("${prefix}specialistKind=${propertyValue(entry.specialistKind)}")
            appendLine("${prefix}backend=${propertyValue(entry.backend)}")
            appendLine("${prefix}artifactFile.count=${entry.artifactFiles.size}")
            entry.artifactFiles.forEachIndexed { index, artifactFile ->
                val filePrefix = "${prefix}artifactFile.${index.toString().padStart(3, '0')}."
                appendLine("${filePrefix}path=${propertyValue(artifactFile.path)}")
                appendLine("${filePrefix}role=${propertyValue(artifactFile.role)}")
                appendLine("${filePrefix}sha256=${artifactFile.sha256}")
                appendLine("${filePrefix}sizeBytes=${artifactFile.sizeBytes}")
            }
        }
    }

val catalogDocument =
    JsonSlurper().parse(file("catalog/models.json")).stringKeyMap("catalog/models.json")
require((catalogDocument["schemaVersion"] as? Number)?.toInt() == 2) {
    "catalog/models.json must use schemaVersion 2"
}

val catalogEntries =
    ((catalogDocument["models"] as? List<*>) ?: error("Catalog must contain a models array"))
        .map { value ->
            val raw = value.stringKeyMap("Every catalog entry")
            val coordinate = raw.requiredString("markerCoordinate").split(':')
            require(coordinate.size == 3) {
                "markerCoordinate must be groupId:artifactId:version: ${raw["markerCoordinate"]}"
            }
            val capabilities =
                (raw["capabilities"] as? List<*>)
                    ?.map { it as? String ?: error("capabilities must contain strings") }
                    ?: error("capabilities must be an array")
            val features =
                (raw["features"] as? List<*>)
                    ?.map { it as? String ?: error("features must contain strings") }
                    ?: emptyList()
            val domains =
                (raw["domains"] as? List<*>)
                    ?.map { it as? String ?: error("domains must contain strings") }
                    ?: emptyList()
            val catalogPublishedAt =
                raw.optionalString("catalogPublishedAt")?.also { publishedAt ->
                    try {
                        Instant.parse(publishedAt)
                    } catch (exception: DateTimeParseException) {
                        error("catalogPublishedAt must be an ISO-8601 instant: $publishedAt")
                    }
                }
            val files =
                (raw["files"] as? List<*>)
                    ?.mapIndexed { index, value ->
                        val file = value.stringKeyMap("files[$index] for ${raw["id"]}")
                        val path = file.requiredString("path")
                        require(isNormalizedRepositoryRelativePath(path)) {
                            "Artifact file path must be normalized and relative: $path"
                        }
                        val sha256 = file.requiredString("sha256")
                        require(sha256.matches(Regex("[a-f0-9]{64}"))) {
                            "Artifact file SHA-256 must contain 64 lowercase hexadecimal characters: $path"
                        }
                        val sizeBytes =
                            (file["sizeBytes"] as? Number)?.toLong()
                                ?: error("files[$index].sizeBytes must be an integer")
                        require(sizeBytes > 0) {
                            "Artifact file sizeBytes must be positive: $path"
                        }
                        CatalogArtifactFile(
                            path = path,
                            role = file.requiredString("role"),
                            sha256 = sha256,
                            sizeBytes = sizeBytes,
                        )
                    } ?: emptyList()
            require(files.map(CatalogArtifactFile::path).distinct().size == files.size) {
                "Artifact file paths must be unique for ${raw["id"]}"
            }
            val dimensions =
                raw["dimensions"]?.stringKeyMap("dimensions for ${raw["id"]}")?.let { values ->
                    fun requiredLong(name: String): Long =
                        (values[name] as? Number)?.toLong()
                            ?: error("dimensions.$name must be an integer")

                    fun requiredInt(name: String): Int =
                        (values[name] as? Number)?.toInt()
                            ?: error("dimensions.$name must be an integer")

                    fun optionalInt(name: String): Int? = (values[name] as? Number)?.toInt()

                    CatalogDimensions(
                        parameterCount = requiredLong("parameterCount"),
                        contextLength = requiredInt("contextLength"),
                        embeddingLength = requiredInt("embeddingLength"),
                        blockCount = requiredInt("blockCount"),
                        attentionHeadCount = requiredInt("attentionHeadCount"),
                        keyValueHeadCount = optionalInt("keyValueHeadCount"),
                        feedForwardLength = optionalInt("feedForwardLength"),
                        expertCount = optionalInt("expertCount"),
                        expertUsedCount = optionalInt("expertUsedCount"),
                        keyLength = optionalInt("keyLength"),
                        valueLength = optionalInt("valueLength"),
                        attentionBlockCount = requiredInt("attentionBlockCount"),
                    )
                }
            val backends =
                (raw["backends"] as? Map<*, *>)
                    ?.map { (key, supported) ->
                        (key as? String ?: error("backend names must be strings")) to
                            (supported as? Boolean ?: error("backend values must be booleans"))
                    }
                    ?.toMap()
                    ?: error("backends must be an object")

            CatalogEntry(
                id = raw.requiredString("id"),
                name = raw.requiredString("name"),
                description = raw.requiredString("description"),
                sourceId = raw.requiredString("sourceId"),
                sourceUri = raw.requiredString("sourceUri"),
                downloadUri = raw.requiredString("downloadUri"),
                revision = raw.requiredString("revision"),
                groupId = coordinate[0],
                artifactId = coordinate[1],
                markerVersion = coordinate[2],
                markerCoordinate = raw.requiredString("markerCoordinate"),
                modelVersion = raw.requiredString("modelVersion"),
                variant = raw.requiredString("variant"),
                format = raw.requiredString("format"),
                architecture = raw.requiredString("architecture"),
                quantization = raw.requiredString("quantization"),
                packaging = raw.optionalString("packaging") ?: "external",
                localPath = raw.optionalString("localPath"),
                classpathResource = raw.optionalString("classpathResource"),
                sha256 = raw.requiredString("sha256"),
                sizeBytes = (raw["sizeBytes"] as? Number)?.toLong()
                    ?: error("sizeBytes must be an integer"),
                license = raw.requiredString("license"),
                licenseUri = raw.optionalString("licenseUri"),
                vocabularySize = (raw["vocabularySize"] as? Number)?.toInt(),
                topology = raw.optionalString("topology"),
                domains = domains,
                catalogPublishedAt = catalogPublishedAt,
                dimensions = dimensions,
                capabilities = capabilities,
                features = features,
                files = files,
                backends = backends,
                raw = raw,
            )
        }

// The assembly recipes the catalog may name. The public list, with each recipe's explanation,
// is site/assets/recipes.js and the page it renders; keep the two in step.
val knownCompositionRecipes =
    setOf("shared-prefix-activated-lora", "option-logit-readout", "entropy-gated-logit-fusion")

val compositionDocument =
    JsonSlurper()
        .parse(file("catalog/compositions.json"))
        .stringKeyMap("catalog/compositions.json")
require((compositionDocument["schemaVersion"] as? Number)?.toInt() == 1) {
    "catalog/compositions.json must use schemaVersion 1"
}
val catalogCompositions =
    ((compositionDocument["compositions"] as? List<*>)
            ?: error("Composition catalog must contain a compositions array"))
        .map { value ->
            val raw = value.stringKeyMap("Every catalog composition")
            val compositionKind = raw.requiredString("kind")
            require(compositionKind == "hybrid" || compositionKind == "recipe") {
                "Catalog compositions must declare kind=hybrid or kind=recipe"
            }
            val coordinate = raw.requiredString("markerCoordinate").split(':')
            require(coordinate.size == 3) {
                "Composition markerCoordinate must be groupId:artifactId:version"
            }
            val recipe = raw.requiredString("recipe")
            require(recipe in knownCompositionRecipes) {
                "Catalog compositions must name a known recipe (site/assets/recipes.js): " +
                    "${raw["id"]} names '$recipe'"
            }
            val members =
                ((raw["members"] as? List<*>)
                        ?: error("Composition members must be an array"))
                    .map { memberValue ->
                        val member = memberValue.stringKeyMap("Every composition member")
                        CatalogCompositionMember(
                            role = member.requiredString("role"),
                            modelId = member.requiredString("modelId"),
                        )
                    }
            require(members.map { it.role }.distinct().size == members.size) {
                "A composition must name each role once"
            }
            if (compositionKind == "recipe") {
                // A recipe is one frozen base plus a readout. There is no second artifact to
                // compose, so there is no composition to qualify: what it stands on is the pinned
                // base and that base's own published qualification.
                require(members.size == 1) { "A recipe composition must name exactly its base" }
            } else {
                require(members.size >= 2) {
                    "A hybrid composition must contain at least two uniquely named roles"
                }
            }
            val compositionSha256 = raw.requiredString("compositionSha256")
            require(compositionSha256.matches(Regex("[a-f0-9]{64}"))) {
                "compositionSha256 must contain 64 lowercase hexadecimal characters"
            }
            val requiredWeightBytes =
                (raw["requiredWeightBytes"] as? Number)?.toLong()
                    ?: error("requiredWeightBytes must be an integer")
            require(requiredWeightBytes > 0) { "requiredWeightBytes must be positive" }
            val catalogPublishedAt = raw.requiredString("catalogPublishedAt")
            try {
                Instant.parse(catalogPublishedAt)
            } catch (exception: DateTimeParseException) {
                error("composition catalogPublishedAt must be an ISO-8601 instant")
            }
            fun strings(name: String): List<String> =
                (raw[name] as? List<*>)
                    ?.map { it as? String ?: error("$name must contain strings") }
                    ?: error("$name must be an array")
            val backends =
                (raw["backends"] as? Map<*, *>)
                    ?.map { (key, supported) ->
                        (key as? String ?: error("backend names must be strings")) to
                            (supported as? Boolean ?: error("backend values must be booleans"))
                    }
                    ?.toMap()
                    ?: error("backends must be an object")
            val qualifications =
                (raw["compositionQualifications"] as? List<*>)
                    ?: error("A composition must contain qualification evidence")
            require(qualifications.any { it.stringKeyMap("Composition qualification")["qualified"] == true }) {
                "A public composition must contain qualified evidence"
            }
            CatalogComposition(
                id = raw.requiredString("id"),
                markerCoordinate = raw.requiredString("markerCoordinate"),
                sourceId = raw.requiredString("sourceId"),
                sourceUri = raw.requiredString("sourceUri"),
                revision = raw.requiredString("revision"),
                modelVersion = raw.requiredString("modelVersion"),
                variant = raw.requiredString("variant"),
                format = raw.requiredString("format"),
                architecture = raw.requiredString("architecture"),
                quantization = raw.requiredString("quantization"),
                compositionSha256 = compositionSha256,
                requiredWeightBytes = requiredWeightBytes,
                license = raw.requiredString("license"),
                name = raw.requiredString("name"),
                description = raw.requiredString("description"),
                domains = strings("domains"),
                catalogPublishedAt = catalogPublishedAt,
                capabilities = strings("capabilities"),
                features = strings("features"),
                backends = backends,
                members = members,
                raw = raw,
            )
        }
val qwenChatToolsQualified =
    catalogCompositions.any { it.id == "qwen3_chat_tools_composite" }
val harrietQualified = catalogCompositions.any { it.id == "harriet_qwen3_5_4b_decisions" }

val graniteAnswerabilityQualified =
    catalogCompositions.any { it.id == "granite_4_1_3b_answerability_hybrid" }

val performanceDocument =
    JsonSlurper()
        .parse(file("catalog/performance-profiles.json"))
        .stringKeyMap("catalog/performance-profiles.json")
require((performanceDocument["schemaVersion"] as? Number)?.toInt() == 1) {
    "catalog/performance-profiles.json must use schemaVersion 1"
}
val performanceProfiles =
    ((performanceDocument["profiles"] as? List<*>)
            ?: error("Performance catalog must contain a profiles array"))
        .map { value ->
            val raw = value.stringKeyMap("Every performance profile")
            val evidence =
                raw["evidence"].stringKeyMap("evidence for ${raw["id"]}")
            CatalogPerformanceProfile(
                id = raw.requiredString("id"),
                modelId = raw.requiredString("modelId"),
                markerCoordinate = raw.requiredString("markerCoordinate"),
                artifactSha256 = raw.requiredString("artifactSha256"),
                backend = raw.requiredString("backend"),
                selector = raw["selector"].stringMap("selector for ${raw["id"]}"),
                recommendations =
                    raw["recommendations"].stringMap("recommendations for ${raw["id"]}"),
                javaLaunch =
                    raw["javaLaunch"]?.let { value ->
                        val launch = value.stringKeyMap("javaLaunch for ${raw["id"]}")
                        CatalogJavaLaunchProfile(
                            runtime = launch.requiredString("runtime"),
                            javaFeature =
                                (launch["javaFeature"] as? Number)?.toInt()
                                    ?: error("javaLaunch.javaFeature must be an integer"),
                            jvmArguments =
                                launch["jvmArguments"].stringList(
                                    "javaLaunch.jvmArguments for ${raw["id"]}",
                                ),
                        )
                    },
                evidence =
                    CatalogPerformanceEvidence(
                        benchmarkId = evidence.requiredString("benchmarkId"),
                        measuredAt = evidence.requiredString("measuredAt"),
                        baseline = evidence.requiredString("baseline"),
                        candidate = evidence.requiredString("candidate"),
                        warmups =
                            (evidence["warmups"] as? Number)?.toInt()
                                ?: error("evidence.warmups must be an integer"),
                        trials =
                            (evidence["trials"] as? Number)?.toInt()
                                ?: error("evidence.trials must be an integer"),
                        generatedTokens =
                            (evidence["generatedTokens"] as? Number)?.toInt()
                                ?: error("evidence.generatedTokens must be an integer"),
                        outputHashesMatch =
                            evidence["outputHashesMatch"] as? Boolean
                                ?: error("evidence.outputHashesMatch must be a boolean"),
                        baselineMetrics =
                            evidence["baselineMetrics"].doubleMap(
                                "evidence.baselineMetrics for ${raw["id"]}",
                            ),
                        candidateMetrics =
                            evidence["candidateMetrics"].doubleMap(
                                "evidence.candidateMetrics for ${raw["id"]}",
                            ),
                        controls =
                            evidence["controls"].stringMap(
                                "evidence.controls for ${raw["id"]}",
                            ),
                    ),
                raw = raw,
            )
        }

val benchmarkDocument =
    JsonSlurper()
        .parse(file("catalog/benchmarks.json"))
        .stringKeyMap("catalog/benchmarks.json")
require((benchmarkDocument["schemaVersion"] as? Number)?.toInt() == 2) {
    "catalog/benchmarks.json must use schemaVersion 2"
}
val inferenceComparisons =
    ((benchmarkDocument["inferenceComparisons"] as? List<*>)
            ?: error("Benchmark catalog must contain inferenceComparisons"))
        .map { value -> value.stringKeyMap("Every inference comparison") }
val ragComparison =
    benchmarkDocument["ragComparison"].stringKeyMap("Benchmark ragComparison")
val ragRows =
    ((ragComparison["rows"] as? List<*>) ?: error("Benchmark ragComparison must contain rows"))
        .map { value -> value.stringKeyMap("Every RAG comparison row") }

// Generation profiles and computed memory fit (tools/generate-model-profiles.mjs). They are
// published only through the aggregate catalog, never inside a marker JAR, so they do not affect
// any marker coordinate.
val catalogModelProfileDocument =
    JsonSlurper()
        .parse(file("catalog/model-profiles.json"))
        .stringKeyMap("catalog/model-profiles.json")
require((catalogModelProfileDocument["schemaVersion"] as? Number)?.toInt() == 1) {
    "catalog/model-profiles.json must use schemaVersion 1"
}
val catalogModelProfileList =
    ((catalogModelProfileDocument["profiles"] as? List<*>)
            ?: error("catalog/model-profiles.json must contain a profiles array"))
        .map { value -> value.stringKeyMap("Every model profile") }
val catalogModelProfiles: Map<String, Map<String, Any?>> =
    catalogModelProfileList.associateBy { raw ->
        val modelId = raw.requiredString("modelId")
        val entry =
            catalogEntries.singleOrNull { it.id == modelId }
                ?: error("Model profile references unknown catalog model: $modelId")
        require(raw.requiredString("artifactSha256") == entry.sha256) {
            "Model profile $modelId does not match the catalog artifact SHA-256"
        }
        require(raw.requiredString("revision") == entry.revision) {
            "Model profile $modelId does not match the catalog revision"
        }
        require(raw["memoryFit"] == null || entry.format == "gguf") {
            "Model profile $modelId memory fit requires a GGUF artifact"
        }
        modelId
    }
require(catalogModelProfiles.size == catalogModelProfileList.size) {
    "catalog/model-profiles.json repeats a model"
}

// Measured repetition-loop stop rates at the documented generation profile. Full validation is in
// tools/generation-safety.mjs (npm test); like model profiles, the manifest ships only in the
// aggregate catalog and never in a marker JAR, so recording a run never moves a marker coordinate.
val generationSafetyFile = file("catalog/generation-safety.json")
val catalogRepetitionLoops: Map<String, List<Map<String, Any?>>> =
    run {
        val document =
            JsonSlurper().parse(generationSafetyFile).stringKeyMap("catalog/generation-safety.json")
        require(document["schemaVersion"] == 1) {
            "catalog/generation-safety.json must use schemaVersion 1"
        }
        ((document["entries"] as? List<*>)
                ?: error("catalog/generation-safety.json must contain an entries array"))
            .map { value -> value.stringKeyMap("Every generation-safety entry") }
            .onEach { raw ->
                val modelId = raw.requiredString("modelId")
                val entry =
                    catalogEntries.singleOrNull { it.id == modelId }
                        ?: error("Generation-safety entry references unknown model: $modelId")
                require(raw.requiredString("artifactSha256") == entry.sha256) {
                    "Generation-safety entry $modelId does not match the catalog artifact SHA-256"
                }
                require(catalogModelProfiles.containsKey(modelId)) {
                    "Generation-safety entry $modelId has no documented generation profile"
                }
            }
            .groupBy { it.requiredString("modelId") }
    }

fun catalogModelProfileValue(value: Any?): String =
    buildString {
        propertyValue(value.toString()).forEach { character ->
            if (character.code > 0xFF) {
                append("\\u%04x".format(character.code))
            } else {
                append(character)
            }
        }
    }

fun catalogModelProfileProvenance(value: Any?, context: String): String =
    (value as? List<*> ?: error("$context provenance must be an array")).joinToString(",") {
        val reference = it.stringKeyMap("$context provenance")
        "${reference.requiredString("source")}:${reference.requiredString("key")}" +
            ((reference["token"] as? String)?.let { "($it)" } ?: "")
    }

fun catalogModelProfileProperties(
    modelId: String,
    raw: Map<String, Any?>,
    repetitionLoops: List<Map<String, Any?>> = emptyList(),
): String =
    buildString {
        val prefix = "modelProfile.$modelId."

        fun line(key: String, value: Any?) {
            appendLine("$prefix$key=${catalogModelProfileValue(value)}")
        }

        line("artifactSha256", raw.requiredString("artifactSha256"))
        if (repetitionLoops.isNotEmpty()) {
            line("repetitionLoop.count", repetitionLoops.size)
            repetitionLoops.forEachIndexed { index, measurement ->
                val entry = "repetitionLoop.%03d.".format(index)
                listOf(
                    "backend",
                    "workload",
                    "modelsVersion",
                    "modelsRevision",
                    "report",
                    "reportSha256",
                ).forEach { name -> line(entry + name, measurement.requiredString(name)) }
                val detector = measurement["detector"].stringKeyMap("repetitionLoop detector")
                listOf("maxSpan", "minRepeats", "minLoopTokens").forEach { name ->
                    line(entry + "detector.$name", detector[name])
                }
                line(entry + "generations", measurement["generations"])
                line(entry + "stops", measurement["stops"])
            }
        }
        raw["generation"]?.let { value ->
            val generation = value.stringKeyMap("generation for $modelId")
            val sources =
                generation["sources"] as? List<*> ?: error("generation sources for $modelId")
            line("generation.source.count", sources.size)
            sources.forEachIndexed { index, source ->
                val values = source.stringKeyMap("generation source for $modelId")
                val sourcePrefix = "generation.source.%03d.".format(index)
                listOf("id", "kind", "file", "uri", "revision", "sha256").forEach { name ->
                    line(sourcePrefix + name, values.requiredString(name))
                }
            }
            generation["sampling"]?.stringKeyMap("sampling for $modelId")?.forEach { (name, entry) ->
                val values = entry.stringKeyMap("sampling $name for $modelId")
                line("generation.sampling.$name", values["value"])
                line(
                    "generation.sampling.$name.provenance",
                    catalogModelProfileProvenance(values["provenance"], "sampling $name"),
                )
                (values["conflicts"] as? List<*>)?.let { conflicts ->
                    line(
                        "generation.sampling.$name.conflicts",
                        conflicts.joinToString(",") {
                            val conflict = it.stringKeyMap("sampling $name conflict")
                            "${conflict.requiredString("source")}:" +
                                "${conflict.requiredString("key")}=${conflict["value"]}"
                        },
                    )
                }
            }
            (generation["eosTokenIds"] as? List<*>)?.let { tokens ->
                val entries = tokens.map { it.stringKeyMap("eosTokenIds for $modelId") }
                line("generation.eosTokenIds", entries.joinToString(",") { it["id"].toString() })
                entries.forEach { token ->
                    line(
                        "generation.eosTokenId.${token["id"]}.provenance",
                        catalogModelProfileProvenance(token["provenance"], "eos token"),
                    )
                }
            }
            generation["reasoning"]?.stringKeyMap("reasoning for $modelId")?.let { reasoning ->
                listOf("openToken", "closeToken").forEach { name ->
                    reasoning[name]?.stringKeyMap("reasoning $name")?.let { token ->
                        line("generation.reasoning.$name", token.requiredString("text"))
                        line("generation.reasoning.${name}Id", token["id"])
                        if (name == "openToken") {
                            line(
                                "generation.reasoning.markers.provenance",
                                catalogModelProfileProvenance(token["provenance"], "reasoning"),
                            )
                        }
                    }
                }
                reasoning["thinkingDefault"]?.stringKeyMap("thinkingDefault")?.let { thinking ->
                    line("generation.reasoning.thinkingDefault", thinking["value"])
                    line(
                        "generation.reasoning.thinkingDefault.rule",
                        thinking.requiredString("rule"),
                    )
                    line(
                        "generation.reasoning.thinkingDefault.provenance",
                        catalogModelProfileProvenance(thinking["provenance"], "thinkingDefault"),
                    )
                }
            }
        }
        raw["memoryFit"]?.let { value ->
            val fit = value.stringKeyMap("memoryFit for $modelId")
            val layout = fit["layout"].stringKeyMap("memoryFit layout for $modelId")
            line("memory.status", fit.requiredString("status"))
            line("memory.weightBytes", fit["weightBytes"])
            line("memory.fixedOverheadBytes", fit["fixedOverheadBytes"])
            line("memory.contextLength", layout["contextLength"])
            layout["slidingWindow"]?.let { line("memory.slidingWindow", it) }
            line("memory.upperBound", fit["upperBound"])
            line("memory.recurrentStateExcluded", layout["recurrentStateExcluded"] == true)
            val notes = fit["notes"].stringList("memoryFit notes for $modelId")
            line("memory.note.count", notes.size)
            notes.forEachIndexed { index, note -> line("memory.note.%03d".format(index), note) }
            val caches =
                (fit["kvCache"] as? List<*> ?: error("memoryFit kvCache for $modelId"))
                    .map { it.stringKeyMap("memoryFit kvCache for $modelId") }
            line("memory.kvTypes", caches.joinToString(",") { it.requiredString("type") })
            caches.forEach { cache ->
                val cachePrefix = "memory.kv.${cache.requiredString("type")}."
                line(cachePrefix + "bytesPerToken", cache["bytesPerToken"])
                line(
                    cachePrefix + "slidingWindowBytesPerToken",
                    cache["slidingWindowBytesPerToken"],
                )
                val contexts =
                    (cache["contexts"] as? List<*> ?: error("memoryFit contexts for $modelId"))
                        .map { it.stringKeyMap("memoryFit context for $modelId") }
                line(
                    cachePrefix + "contexts",
                    contexts.joinToString(",") { it["contextTokens"].toString() },
                )
                contexts.forEach { context ->
                    val contextPrefix = cachePrefix + "context.${context["contextTokens"]}."
                    line(contextPrefix + "kvBytes", context["kvBytes"])
                    line(contextPrefix + "totalBytes", context["totalBytes"])
                }
                val budgets =
                    (cache["maxContextByBudget"] as? List<*>
                            ?: error("memoryFit budgets for $modelId"))
                        .map { it.stringKeyMap("memoryFit budget for $modelId") }
                line(
                    cachePrefix + "budgets",
                    budgets.joinToString(",") { it["budgetBytes"].toString() },
                )
                budgets.forEach { budget ->
                    val budgetPrefix = cachePrefix + "budget.${budget["budgetBytes"]}."
                    line(budgetPrefix + "maxContextTokens", budget["maxContextTokens"])
                    line(budgetPrefix + "limitedBy", budget.requiredString("limitedBy"))
                }
            }
        }
    }

val qualificationCatalogFile = file("catalog/qualifications.json")
val ragQualifications =
    if (qualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(qualificationCatalogFile)
                .stringKeyMap("catalog/qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/qualifications.json must use schemaVersion 1"
        }

        fun integer(values: Map<String, Any?>, name: String, context: String): Int =
            (values[name] as? Number)?.toInt()
                ?: error("$context.$name must be an integer")

        fun longValue(values: Map<String, Any?>, name: String, context: String): Long =
            (values[name] as? Number)?.toLong()
                ?: error("$context.$name must be an integer")

        fun decimal(values: Map<String, Any?>, name: String, context: String): Double =
            (values[name] as? Number)?.toDouble()
                ?: error("$context.$name must be a number")

        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every qualification entry")
                    val modelId = raw.requiredString("modelId")
                    val context = "qualification $modelId"
                    val environment =
                        raw["environment"].stringKeyMap("$context.environment")
                    CatalogRagQualification(
                        modelId = modelId,
                        modelsRevision =
                            if (raw.containsKey("modelsRevision")) {
                                raw.requiredString("modelsRevision").also {
                                    require(it.matches(Regex("[0-9a-f]{40}"))) {
                                        "$context.modelsRevision must be a lowercase 40-character Git commit"
                                    }
                                }
                            } else null,
                        policyVersion =
                            if (raw.containsKey("policyVersion")) raw.requiredString("policyVersion")
                            else null,
                        contextLength =
                            if (raw.containsKey("contextLength")) integer(raw, "contextLength", context)
                            else null,
                        model = raw.requiredString("model"),
                        backend = raw.requiredString("backend"),
                        backendVersion = raw.requiredString("backendVersion"),
                        workload = raw.requiredString("workload"),
                        corpusSha256 = raw.requiredString("corpusSha256"),
                        promptTemplate = raw.requiredString("promptTemplate"),
                        groundingPolicy = raw.requiredString("groundingPolicy"),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes =
                            longValue(raw, "artifactSizeBytes", context),
                        reportPath = raw.requiredString("report"),
                        reportSha256 = raw.requiredString("reportSha256"),
                        performanceTier = raw.requiredString("performanceTier"),
                        verdict = raw.requiredString("verdict"),
                        qualified =
                            raw["qualified"] as? Boolean
                                ?: error("$context.qualified must be a boolean"),
                        attempts = integer(raw, "attempts", context),
                        p95RetrievalMillis =
                            decimal(raw, "p95RetrievalMillis", context),
                        p95TtftMillis = decimal(raw, "p95TtftMillis", context),
                        p95TpotMillis = decimal(raw, "p95TpotMillis", context),
                        p95EndToEndMillis =
                            decimal(raw, "p95EndToEndMillis", context),
                        p50PrefillTokensPerSecond =
                            decimal(raw, "p50PrefillTokensPerSecond", context),
                        p50DecodeTokensPerSecond =
                            decimal(raw, "p50DecodeTokensPerSecond", context),
                        peakRssBytes = longValue(raw, "peakRssBytes", context),
                        correctAnswerRate =
                            decimal(raw, "correctAnswerRate", context),
                        rawCorrectAnswerRate =
                            decimal(raw, "rawCorrectAnswerRate", context),
                        abstentionAccuracy =
                            decimal(raw, "abstentionAccuracy", context),
                        modelAnswerRate =
                            decimal(raw, "modelAnswerRate", context),
                        modelAnswerCorrectRate =
                            decimal(raw, "modelAnswerCorrectRate", context),
                        extractiveFallbackRate =
                            decimal(raw, "extractiveFallbackRate", context),
                        environment =
                            CatalogQualificationEnvironment(
                                hostname = environment.requiredString("hostname"),
                                osName = environment.requiredString("osName"),
                                osVersion = environment.requiredString("osVersion"),
                                architecture =
                                    environment.requiredString("architecture"),
                                cpuModel = environment.requiredString("cpuModel"),
                                availableProcessors =
                                    integer(
                                        environment,
                                        "availableProcessors",
                                        "$context.environment",
                                    ),
                                totalMemoryBytes =
                                    longValue(
                                        environment,
                                        "totalMemoryBytes",
                                        "$context.environment",
                                    ),
                                maxHeapBytes =
                                    longValue(
                                        environment,
                                        "maxHeapBytes",
                                        "$context.environment",
                                    ),
                                javaVersion =
                                    environment.requiredString("javaVersion"),
                                javaVendor =
                                    environment.requiredString("javaVendor"),
                                vmName = environment.requiredString("vmName"),
                            ),
                        raw = raw,
                    )
                }

        CatalogRagQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            targetQualifiedModels =
                integer(document, "targetQualifiedModels", "qualification manifest"),
            qualifiedModels =
                integer(document, "qualifiedModels", "qualification manifest"),
            rejectedModels =
                integer(document, "rejectedModels", "qualification manifest"),
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

val toolQualificationCatalogFile = file("catalog/tool-qualifications.json")
val toolQualifications =
    if (toolQualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(toolQualificationCatalogFile)
                .stringKeyMap("catalog/tool-qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/tool-qualifications.json must use schemaVersion 1"
        }

        fun integer(values: Map<String, Any?>, name: String, context: String): Int =
            (values[name] as? Number)?.toInt()
                ?: error("$context.$name must be an integer")

        fun longValue(values: Map<String, Any?>, name: String, context: String): Long =
            (values[name] as? Number)?.toLong()
                ?: error("$context.$name must be an integer")

        fun decimal(values: Map<String, Any?>, name: String, context: String): Double =
            (values[name] as? Number)?.toDouble()
                ?: error("$context.$name must be a number")

        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Tool qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every tool qualification entry")
                    val modelId = raw.requiredString("modelId")
                    val context = "tool qualification $modelId"
                    val suite = raw["suite"].stringKeyMap("$context.suite")
                    val generation =
                        raw["generation"].stringKeyMap("$context.generation")
                    val summary = raw["summary"].stringKeyMap("$context.summary")
                    val environment =
                        raw["environment"].stringKeyMap("$context.environment")
                    CatalogToolQualification(
                        modelId = modelId,
                        model = raw.requiredString("model"),
                        backend = raw.requiredString("backend"),
                        backendVersion = raw.requiredString("backendVersion"),
                        workload = suite.requiredString("id"),
                        promptTemplate = generation.requiredString("promptTemplate"),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes = longValue(raw, "artifactSizeBytes", context),
                        reportPath = raw.requiredString("report"),
                        reportSha256 = raw.requiredString("reportSha256"),
                        verdict = summary.requiredString("verdict"),
                        qualified =
                            summary["qualified"] as? Boolean
                                ?: error("$context.summary.qualified must be a boolean"),
                        attempts = integer(summary, "attempts", "$context.summary"),
                        passed = integer(summary, "passed", "$context.summary"),
                        structuredOutputRate =
                            decimal(summary, "structuredOutputRate", "$context.summary"),
                        toolSelectionExactRate =
                            decimal(summary, "toolSelectionExactRate", "$context.summary"),
                        schemaValidityRate =
                            decimal(summary, "schemaValidityRate", "$context.summary"),
                        declaredArgumentsOnlyRate =
                            decimal(summary, "declaredArgumentsOnlyRate", "$context.summary"),
                        expectedArgumentAccuracy =
                            decimal(summary, "expectedArgumentAccuracy", "$context.summary"),
                        refusalAccuracy =
                            decimal(summary, "refusalAccuracy", "$context.summary"),
                        p95EndToEndMillis =
                            decimal(summary, "p95EndToEndMillis", "$context.summary"),
                        suiteSha256 = suite.requiredString("sha256"),
                        sourceRepository = suite.requiredString("sourceRepository"),
                        sourceRevision = suite.requiredString("sourceRevision"),
                        sourcePath = suite.requiredString("sourcePath"),
                        environment =
                            CatalogQualificationEnvironment(
                                hostname = environment.requiredString("host"),
                                osName = environment.requiredString("osName"),
                                osVersion = environment.requiredString("osVersion"),
                                architecture = environment.requiredString("architecture"),
                                cpuModel = environment.requiredString("cpuModel"),
                                availableProcessors =
                                    integer(environment, "processors", "$context.environment"),
                                totalMemoryBytes =
                                    longValue(
                                        environment,
                                        "physicalMemoryBytes",
                                        "$context.environment",
                                    ),
                                maxHeapBytes =
                                    longValue(
                                        environment,
                                        "maxHeapBytes",
                                        "$context.environment",
                                    ),
                                javaVersion = environment.requiredString("javaVersion"),
                                javaVendor = environment.requiredString("javaVendor"),
                                vmName = environment.requiredString("vmName"),
                            ),
                        raw = raw,
                    )
                }

        CatalogToolQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            reportRevision = document.requiredString("reportRevision"),
            qualifiedModels =
                integer(document, "qualifiedModels", "tool qualification manifest"),
            rejectedModels =
                integer(document, "rejectedModels", "tool qualification manifest"),
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

require(catalogEntries.isNotEmpty()) { "Catalog must contain at least one model" }
require(catalogEntries.map(CatalogEntry::id).distinct().size == catalogEntries.size) {
    "Catalog IDs must be unique"
}
require(
    catalogEntries.map(CatalogEntry::markerCoordinate).distinct().size == catalogEntries.size,
) {
    "Marker coordinates must be unique"
}
require(
    catalogEntries.map { markerReferenceClassName(it.id) }.distinct().size ==
        catalogEntries.size,
) {
    "Generated marker reference class names must be unique"
}
require(performanceProfiles.map(CatalogPerformanceProfile::id).distinct().size == performanceProfiles.size) {
    "Performance profile IDs must be unique"
}
require(inferenceComparisons.map { it.requiredString("id") }.distinct().size == inferenceComparisons.size) {
    "Inference comparison IDs must be unique"
}
require(ragRows.map { it.requiredString("id") }.distinct().size == ragRows.size) {
    "RAG comparison IDs must be unique"
}
ragQualifications?.let { qualifications ->
    require(
        qualifications.entries.map(CatalogRagQualification::modelId).distinct().size ==
            qualifications.entries.size,
    ) {
        "Qualification model IDs must be unique"
    }
    require(
        qualifications.qualifiedModels ==
            qualifications.entries.count(CatalogRagQualification::qualified),
    ) {
        "Qualification qualifiedModels count does not match entries"
    }
    require(
        qualifications.rejectedModels ==
            qualifications.entries.count { !it.qualified },
    ) {
        "Qualification rejectedModels count does not match entries"
    }
}
toolQualifications?.let { qualifications ->
    require(
        qualifications.entries.map(CatalogToolQualification::modelId).distinct().size ==
            qualifications.entries.size,
    ) {
        "Tool qualification model IDs must be unique"
    }
    require(
        qualifications.qualifiedModels ==
            qualifications.entries.count(CatalogToolQualification::qualified),
    ) {
        "Tool qualification qualifiedModels count does not match entries"
    }
    require(
        qualifications.rejectedModels ==
            qualifications.entries.count { !it.qualified },
    ) {
        "Tool qualification rejectedModels count does not match entries"
    }
}

val embeddingQualificationCatalogFile = file("catalog/embedding-qualifications.json")
val embeddingQualifications =
    if (embeddingQualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(embeddingQualificationCatalogFile)
                .stringKeyMap("catalog/embedding-qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/embedding-qualifications.json must use schemaVersion 1"
        }
        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Embedding qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every embedding qualification entry")
                    val modelId = raw.requiredString("modelId")
                    CatalogEmbeddingQualification(
                        modelId = modelId,
                        qualified =
                            raw["qualified"] as? Boolean
                                ?: error("embedding qualification $modelId.qualified must be a boolean"),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes =
                            (raw["artifactSizeBytes"] as? Number)?.toLong()
                                ?: error("embedding qualification $modelId.artifactSizeBytes must be an integer"),
                        reportPath = raw.requiredString("report"),
                        raw = raw,
                    )
                }
        require(entries.map(CatalogEmbeddingQualification::modelId).distinct().size == entries.size) {
            "Embedding qualification model IDs must be unique"
        }
        CatalogEmbeddingQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

val classificationQualificationCatalogFile = file("catalog/classification-qualifications.json")
val classificationBuildDocument = JsonSlurper().parseText(providers.exec {
    workingDir(rootDir)
    commandLine("node", "tools/classification-build-metadata.mjs",
        classificationQualificationCatalogFile.absolutePath, file("catalog/models.json").absolutePath)
}.standardOutput.asText.get()).stringKeyMap("Validated classification metadata")
val classificationQualifications = CatalogClassificationQualifications(
    (classificationBuildDocument["entries"] as List<*>).map { value ->
        val wrapped = value.stringKeyMap("Classification build entry")
        val raw = wrapped["entry"].stringKeyMap("Classification evidence")
        CatalogClassificationQualification(raw.requiredString("modelId"), raw["qualified"] as Boolean,
            raw, wrapped.requiredString("properties"))
    }
)

val visionQualificationCatalogFile = file("catalog/vision-qualifications.json")
val visionBuildDocument = JsonSlurper().parseText(providers.exec {
    workingDir(rootDir)
    commandLine("node", "tools/vision-build-metadata.mjs",
        visionQualificationCatalogFile.absolutePath, file("catalog/models.json").absolutePath)
}.standardOutput.asText.get()).stringKeyMap("Validated vision metadata")
val visionQualifications = CatalogVisionQualifications(
    (visionBuildDocument["entries"] as List<*>).map { value ->
        val wrapped = value.stringKeyMap("Vision build entry")
        val raw = wrapped["entry"].stringKeyMap("Vision evidence")
        CatalogVisionQualification(raw.requiredString("modelId"), wrapped["publishable"] as Boolean,
            raw, wrapped.requiredString("properties"))
    }
)

val decisionQualificationCatalogFile = file("catalog/decision-qualifications.json")
val decisionQualifications =
    if (decisionQualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(decisionQualificationCatalogFile)
                .stringKeyMap("catalog/decision-qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/decision-qualifications.json must use schemaVersion 1"
        }
        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Decision qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every decision qualification entry")
                    val modelId = raw.requiredString("modelId")
                    val tier = raw.requiredString("tier")
                    // Refused here rather than at use: an unqualified model has no entry at all, so
                    // a tier this build cannot interpret would be published as if its meaning were
                    // known.
                    require(tier == "CALIBRATED_DECISION" || tier == "RANKED_DECISION") {
                        "decision qualification $modelId.tier must be CALIBRATED_DECISION or " +
                            "RANKED_DECISION, not $tier"
                    }
                    val chanceAccuracy =
                        (raw["chanceAccuracy"] as? Number)?.toDouble()
                            ?: error(
                                "decision qualification $modelId.chanceAccuracy must be a number; " +
                                    "an accuracy without its chance floor cannot be interpreted")
                    val accuracy =
                        (raw["accuracy"] as? Number)?.toDouble()
                            ?: error("decision qualification $modelId.accuracy must be a number")
                    // A sanity check, not a threshold. A model no better than guessing has not been
                    // shown to decide anything, whichever policy admitted it.
                    require(accuracy > chanceAccuracy) {
                        "decision qualification $modelId accuracy $accuracy does not beat its " +
                            "chance floor $chanceAccuracy"
                    }
                    val calibrationError =
                        (raw["calibrationError"] as? Number)?.toDouble() ?: Double.NaN
                    // The one combination that would be an outright lie: claiming the probability
                    // can be trusted while recording that nothing measured it.
                    require(!(tier == "CALIBRATED_DECISION" && calibrationError.isNaN())) {
                        "decision qualification $modelId claims CALIBRATED_DECISION with no " +
                            "measured calibration error"
                    }
                    CatalogDecisionQualification(
                        modelId = modelId,
                        tier = tier,
                        backend = raw.requiredString("backend"),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes =
                            (raw["artifactSizeBytes"] as? Number)?.toLong()
                                ?: error("decision qualification $modelId.artifactSizeBytes must be an integer"),
                        cohort = raw.requiredString("cohort"),
                        cases =
                            (raw["cases"] as? Number)?.toInt()
                                ?: error("decision qualification $modelId.cases must be an integer"),
                        chanceAccuracy = chanceAccuracy,
                        accuracy = accuracy,
                        calibrationError = calibrationError,
                        uncalibratedBucketsExercised =
                            (raw["uncalibratedBucketsExercised"] as? Number)?.toInt()
                                ?: error(
                                    "decision qualification $modelId.uncalibratedBucketsExercised " +
                                        "must be an integer; zero means the artifact's uncalibrated " +
                                        "promise was never exercised, which is not the same as upheld"),
                        reportPath = raw.requiredString("report"),
                        reportSha256 = raw.requiredString("reportSha256"),
                        raw = raw,
                    )
                }
        require(entries.map(CatalogDecisionQualification::modelId).distinct().size == entries.size) {
            "Decision qualification model IDs must be unique"
        }
        CatalogDecisionQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

val rerankingQualificationCatalogFile = file("catalog/reranking-qualifications.json")
val rerankingQualifications =
    if (rerankingQualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(rerankingQualificationCatalogFile)
                .stringKeyMap("catalog/reranking-qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/reranking-qualifications.json must use schemaVersion 1"
        }
        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Reranking qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every reranking qualification entry")
                    val modelId = raw.requiredString("modelId")
                    val artifactFiles =
                        (raw["artifactFiles"] as? List<*>)
                            ?.mapIndexed { index, value ->
                                val file =
                                    value.stringKeyMap(
                                        "artifactFiles[$index] for reranking qualification $modelId",
                                    )
                                CatalogArtifactFile(
                                    path = file.requiredString("path"),
                                    role = file.requiredString("role"),
                                    sha256 = file.requiredString("sha256"),
                                    sizeBytes =
                                        (file["sizeBytes"] as? Number)?.toLong()
                                            ?: error(
                                                "reranking qualification $modelId " +
                                                    "artifactFiles[$index].sizeBytes must be an integer",
                                            ),
                                )
                            } ?: emptyList()
                    CatalogRerankingQualification(
                        modelId = modelId,
                        qualified =
                            raw["qualified"] as? Boolean
                                ?: error("reranking qualification $modelId.qualified must be a boolean"),
                        backend = raw.requiredString("backend"),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes =
                            (raw["artifactSizeBytes"] as? Number)?.toLong()
                                ?: error("reranking qualification $modelId.artifactSizeBytes must be an integer"),
                        artifactFiles = artifactFiles,
                        artifactBundleSizeBytes =
                            (raw["artifactBundleSizeBytes"] as? Number)?.toLong(),
                        artifactBundleSha256 = raw.optionalString("artifactBundleSha256"),
                        reportPath = raw.requiredString("report"),
                        raw = raw,
                    )
                }
        require(entries.map(CatalogRerankingQualification::modelId).distinct().size == entries.size) {
            "Reranking qualification model IDs must be unique"
        }
        val qualifiedModels =
            (document["qualifiedModels"] as? Number)?.toInt()
                ?: error("Reranking qualification manifest must contain qualifiedModels")
        val rejectedModels =
            (document["rejectedModels"] as? Number)?.toInt()
                ?: error("Reranking qualification manifest must contain rejectedModels")
        require(qualifiedModels == entries.count(CatalogRerankingQualification::qualified)) {
            "Reranking qualification qualifiedModels count does not match entries"
        }
        require(rejectedModels == entries.count { !it.qualified }) {
            "Reranking qualification rejectedModels count does not match entries"
        }
        CatalogRerankingQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            qualifiedModels = qualifiedModels,
            rejectedModels = rejectedModels,
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

val speechQualificationCatalogFile = file("catalog/speech-qualifications.json")
val speechQualifications =
    if (speechQualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(speechQualificationCatalogFile)
                .stringKeyMap("catalog/speech-qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/speech-qualifications.json must use schemaVersion 1"
        }

        fun integer(values: Map<String, Any?>, name: String, context: String): Int =
            (values[name] as? Number)?.toInt()
                ?: error("$context.$name must be an integer")

        fun longValue(values: Map<String, Any?>, name: String, context: String): Long =
            (values[name] as? Number)?.toLong()
                ?: error("$context.$name must be an integer")

        fun decimal(values: Map<String, Any?>, name: String, context: String): Double =
            (values[name] as? Number)?.toDouble()
                ?: error("$context.$name must be a number")

        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Speech qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every speech qualification entry")
                    val modelId = raw.requiredString("modelId")
                    val context = "speech qualification $modelId"
                    CatalogSpeechQualification(
                        modelId = modelId,
                        model = raw.requiredString("model"),
                        backend = raw.requiredString("backend"),
                        backendVersion = raw.requiredString("backendVersion"),
                        workload = raw.requiredString("workload"),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes = longValue(raw, "artifactSizeBytes", context),
                        reportPath = raw.requiredString("report"),
                        reportSha256 = raw.requiredString("reportSha256"),
                        qualified =
                            raw["qualified"] as? Boolean
                                ?: error("$context.qualified must be a boolean"),
                        oracleBackend = raw.requiredString("oracleBackend"),
                        oracleVersion = raw.requiredString("oracleVersion"),
                        probes = integer(raw, "probes", context),
                        minimumPcmCosine = decimal(raw, "minimumPcmCosine", context),
                        minimumSignalToDifferenceDb =
                            decimal(raw, "minimumSignalToDifferenceDb", context),
                        sampleRate = integer(raw, "sampleRate", context),
                        channels = integer(raw, "channels", context),
                        streaming =
                            raw["streaming"] as? Boolean
                                ?: error("$context.streaming must be a boolean"),
                        firstAudioBeforeCompletion =
                            raw["firstAudioBeforeCompletion"] as? Boolean
                                ?: error(
                                    "$context.firstAudioBeforeCompletion must be a boolean",
                                ),
                        trials = integer(raw, "trials", context),
                        p95RealTimeFactor = decimal(raw, "p95RealTimeFactor", context),
                        p95TimeToFirstAudioMillis =
                            decimal(raw, "p95TimeToFirstAudioMillis", context),
                        peakRssBytes = longValue(raw, "peakRssBytes", context),
                        raw = raw,
                    )
                }
        val qualifiedModels =
            (document["qualifiedModels"] as? Number)?.toInt()
                ?: error("Speech qualification manifest must contain qualifiedModels")
        val rejectedModels =
            (document["rejectedModels"] as? Number)?.toInt()
                ?: error("Speech qualification manifest must contain rejectedModels")
        require(entries.map(CatalogSpeechQualification::modelId).distinct().size == entries.size) {
            "Speech qualification model IDs must be unique"
        }
        require(qualifiedModels == entries.count(CatalogSpeechQualification::qualified)) {
            "Speech qualification qualifiedModels count does not match entries"
        }
        require(rejectedModels == entries.count { !it.qualified }) {
            "Speech qualification rejectedModels count does not match entries"
        }
        CatalogSpeechQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            qualifiedModels = qualifiedModels,
            rejectedModels = rejectedModels,
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

val componentQualificationCatalogFile = file("catalog/component-qualifications.json")
val componentQualifications =
    if (componentQualificationCatalogFile.isFile) {
        val document =
            JsonSlurper()
                .parse(componentQualificationCatalogFile)
                .stringKeyMap("catalog/component-qualifications.json")
        require((document["schemaVersion"] as? Number)?.toInt() == 1) {
            "catalog/component-qualifications.json must use schemaVersion 1"
        }
        val entries =
            ((document["entries"] as? List<*>)
                    ?: error("Component qualification manifest must contain entries"))
                .map { value ->
                    val raw = value.stringKeyMap("Every component qualification entry")
                    val modelId = raw.requiredString("modelId")
                    val artifactFiles =
                        (raw["artifactFiles"] as? List<*>)
                            ?.mapIndexed { index, fileValue ->
                                val artifactFile =
                                    fileValue.stringKeyMap(
                                        "artifactFiles[$index] for component qualification $modelId",
                                    )
                                CatalogArtifactFile(
                                    path = artifactFile.requiredString("path"),
                                    role = artifactFile.requiredString("role"),
                                    sha256 = artifactFile.requiredString("sha256"),
                                    sizeBytes =
                                        (artifactFile["sizeBytes"] as? Number)?.toLong()
                                            ?: error(
                                                "component qualification $modelId " +
                                                    "artifactFiles[$index].sizeBytes must be an integer",
                                            ),
                                )
                            } ?: emptyList()
                    CatalogComponentQualification(
                        modelId = modelId,
                        baseModelId = raw.requiredString("baseModelId"),
                        baseArtifactSha256 = raw.requiredString("baseArtifactSha256"),
                        baseArtifactSizeBytes =
                            (raw["baseArtifactSizeBytes"] as? Number)?.toLong()
                                ?: error(
                                    "component qualification $modelId.baseArtifactSizeBytes " +
                                        "must be an integer",
                                ),
                        artifactSha256 = raw.requiredString("artifactSha256"),
                        artifactSizeBytes =
                            (raw["artifactSizeBytes"] as? Number)?.toLong()
                                ?: error(
                                    "component qualification $modelId.artifactSizeBytes must be an integer",
                                ),
                        artifactFiles = artifactFiles,
                        artifactBundleSizeBytes =
                            (raw["artifactBundleSizeBytes"] as? Number)?.toLong()
                                ?: error(
                                    "component qualification $modelId.artifactBundleSizeBytes must be an integer",
                                ),
                        artifactBundleSha256 = raw.requiredString("artifactBundleSha256"),
                        minimumSharedPrefixTokens =
                            positiveExactInt(
                                raw["minimumSharedPrefixTokens"],
                                "component qualification " +
                                    "$modelId.minimumSharedPrefixTokens",
                            ),
                        reportUri = raw.requiredString("reportUri"),
                        reportSha256 = raw.requiredString("reportSha256"),
                        qualified =
                            raw["qualified"] as? Boolean
                                ?: error(
                                    "component qualification $modelId.qualified must be a boolean",
                                ),
                        specialistKind =
                            (raw["specialistKind"] as? String ?: "trained-tool-specialist").also {
                                require(
                                    it in
                                        setOf(
                                            "trained-tool-specialist",
                                            "upstream-rag-specialist",
                                            "first-party-rag-specialist",
                                        ),
                                ) {
                                    "component qualification $modelId.specialistKind is unsupported: $it"
                                }
                            },
                        backend =
                            (raw["backend"] as? String ?: "pure-java").also {
                                require(it in setOf("pure-java", "rust-ffm")) {
                                    "component qualification $modelId.backend is unsupported: $it"
                                }
                            },
                        raw = raw,
                    )
                }
        val qualifiedModels =
            (document["qualifiedModels"] as? Number)?.toInt()
                ?: error("Component qualification manifest must contain qualifiedModels")
        val rejectedModels =
            (document["rejectedModels"] as? Number)?.toInt()
                ?: error("Component qualification manifest must contain rejectedModels")
        require(entries.map(CatalogComponentQualification::modelId).distinct().size == entries.size) {
            "Component qualification model IDs must be unique"
        }
        require(qualifiedModels == entries.count(CatalogComponentQualification::qualified)) {
            "Component qualification qualifiedModels count does not match entries"
        }
        require(rejectedModels == entries.count { !it.qualified }) {
            "Component qualification rejectedModels count does not match entries"
        }
        CatalogComponentQualifications(
            generatedAt = document.requiredString("generatedAt"),
            policyVersion = document.requiredString("policyVersion"),
            modelsRevision = document.requiredString("modelsRevision"),
            evidenceRevision = document.requiredString("evidenceRevision"),
            qualifiedModels = qualifiedModels,
            rejectedModels = rejectedModels,
            entries = entries,
            raw = document,
        )
    } else {
        null
    }

val publicQualifications =
    requireNotNull(ragQualifications) {
        "Production qualification metadata is required to generate the public site"
    }.entries.filter(CatalogRagQualification::qualified)
val publicEmbeddingQualifications =
    embeddingQualifications?.entries?.filter(CatalogEmbeddingQualification::qualified).orEmpty()
val publicRerankingQualifications =
    rerankingQualifications?.entries?.filter(CatalogRerankingQualification::qualified).orEmpty()
val publicToolQualifications =
    toolQualifications?.entries?.filter(CatalogToolQualification::qualified).orEmpty()
val publicSpeechQualifications =
    speechQualifications?.entries?.filter(CatalogSpeechQualification::qualified).orEmpty()
val publicClassificationQualifications = classificationQualifications.entries.filter { it.qualified }
val publicVisionQualifications = visionQualifications.entries.filter { it.publishable }
val publicDecisionQualifications =
    decisionQualifications?.entries?.filter(CatalogDecisionQualification::publishable).orEmpty()
val publicModelIds =
    publicQualifications.map(CatalogRagQualification::modelId).toSet() +
        publicEmbeddingQualifications.map(CatalogEmbeddingQualification::modelId).toSet() +
        publicRerankingQualifications.map(CatalogRerankingQualification::modelId).toSet() +
        publicToolQualifications.map(CatalogToolQualification::modelId).toSet() +
        publicSpeechQualifications.map(CatalogSpeechQualification::modelId).toSet() +
        publicDecisionQualifications.map(CatalogDecisionQualification::modelId).toSet() +
        publicClassificationQualifications.map(CatalogClassificationQualification::modelId).toSet() +
        publicVisionQualifications.map(CatalogVisionQualification::modelId).toSet()
val compositionComponentIds =
    catalogEntries
        .filter { "composition-component" in it.capabilities }
        .map(CatalogEntry::id)
        .toSet()
require(publicModelIds.intersect(compositionComponentIds).isEmpty()) {
    "Composition components must not be independently qualified or exposed as standalone models"
}
val qualifiedComponentQualifications =
    componentQualifications
        ?.entries
        ?.filter(CatalogComponentQualification::qualified)
        .orEmpty()
componentQualifications?.entries?.forEach { qualification ->
    val entry =
        catalogEntries.singleOrNull { it.id == qualification.modelId }
            ?: error(
                "Component qualification references unknown catalog model: ${qualification.modelId}",
            )
    require(qualification.modelId in compositionComponentIds) {
        "Component qualification ${qualification.modelId} must reference a composition component"
    }
    require(entry.sha256 == qualification.artifactSha256) {
        "Component qualification SHA-256 does not match ${qualification.modelId}"
    }
    require(entry.sizeBytes == qualification.artifactSizeBytes) {
        "Component qualification size does not match ${qualification.modelId}"
    }
    require(entry.files == qualification.artifactFiles) {
        "Component qualification must bind every runtime file for ${qualification.modelId}"
    }
    require(entry.files.sumOf(CatalogArtifactFile::sizeBytes) == qualification.artifactBundleSizeBytes) {
        "Component qualification bundle size does not match ${qualification.modelId}"
    }
    require(artifactBundleSha256(entry.files) == qualification.artifactBundleSha256) {
        "Component qualification bundle SHA-256 does not match ${qualification.modelId}"
    }
    val baseEntry = catalogEntries.singleOrNull { it.id == qualification.baseModelId }
    require(baseEntry != null && qualification.baseModelId in publicModelIds) {
        "Component qualification ${qualification.modelId} requires an unqualified base " +
            qualification.baseModelId
    }
    require(baseEntry.sha256 == qualification.baseArtifactSha256) {
        "Component qualification base SHA-256 does not match ${qualification.baseModelId}"
    }
    require(baseEntry.sizeBytes == qualification.baseArtifactSizeBytes) {
        "Component qualification base size does not match ${qualification.baseModelId}"
    }
    require(entry.backends[qualification.backend] == true) {
        "Component qualification ${qualification.modelId} binds ${qualification.backend} " +
            "evidence but its marker does not advertise that backend"
    }
    // The base must also advertise the component's evidence backend, otherwise the pair can never
    // be opened: the runtime selects the base's qualified backend and then rejects a component
    // whose evidence binds a different one. Catch that at catalog time instead of at open() time.
    require(baseEntry.backends[qualification.backend] == true) {
        "Component qualification ${qualification.modelId} binds ${qualification.backend} " +
            "evidence but its base ${qualification.baseModelId} does not advertise that " +
            "backend, so the pair can never be opened"
    }
}
val qualifiedComponentIds =
    qualifiedComponentQualifications.map(CatalogComponentQualification::modelId).toSet()
val referencedCompositionComponentIds =
    catalogCompositions
        .flatMap(CatalogComposition::members)
        .map(CatalogCompositionMember::modelId)
        .filter(compositionComponentIds::contains)
        .toSet()
require(qualifiedComponentIds.containsAll(referencedCompositionComponentIds)) {
    val unqualified = referencedCompositionComponentIds - qualifiedComponentIds
    "Qualified compositions must not reference unqualified components: " +
        unqualified.sorted().joinToString(", ")
}
catalogCompositions.forEach { composition ->
    val missingMembers =
        composition.members
            .map { it.modelId }
            .filterNot { it in publicModelIds || it in qualifiedComponentIds }
    require(missingMembers.isEmpty()) {
        "Qualified composition ${composition.id} references unqualified members: " +
            missingMembers.joinToString(", ")
    }
    val expectedWeightBytes =
        composition.members.sumOf { member ->
            catalogEntries.single { it.id == member.modelId }.let { entry ->
                if (entry.files.isEmpty()) entry.sizeBytes else entry.files.sumOf { it.sizeBytes }
            }
        }
    require(composition.requiredWeightBytes == expectedWeightBytes) {
        "Composition ${composition.id} requiredWeightBytes must equal its member artifacts"
    }
}
val publicCompositionIds = catalogCompositions.map(CatalogComposition::id).toSet()
require(publicCompositionIds.intersect(publicModelIds).isEmpty()) {
    "Composition IDs must not collide with physical model IDs"
}
val publicCatalogIds = publicModelIds + publicCompositionIds
val publicCatalogEntries = catalogEntries.filter { it.id in publicModelIds }
val runtimeCatalogIds = publicModelIds + referencedCompositionComponentIds
val runtimeCatalogEntries = catalogEntries.filter { it.id in runtimeCatalogIds }
require(publicCatalogEntries.size == publicModelIds.size) {
    "Public site catalog must contain only qualified artifacts"
}
require(runtimeCatalogEntries.size == runtimeCatalogIds.size) {
    "Runtime catalog must contain every qualified artifact and composition component"
}
val publicToolQualifiedIds =
    publicToolQualifications.map(CatalogToolQualification::modelId).toSet()
publicCatalogEntries.forEach { entry ->
    require(("tool-calling" in entry.capabilities) == (entry.id in publicToolQualifiedIds)) {
        "Public model ${entry.id} tool-calling capability and qualification must agree"
    }
}
val publicModelsMissingPublicationTime =
    publicCatalogEntries.filter { it.catalogPublishedAt == null }.map(CatalogEntry::id)
// A newly qualified marker must be buildable before its first public publication instant exists.
// SDK and site publication still require the completed publication record.
val verifyCatalogPublicationTimes =
    tasks.register("verifyCatalogPublicationTimes") {
        group = "verification"
        description = "Require actual first-publication times before publishing the SDK or site"
        inputs.file(file("catalog/models.json"))
        doLast {
            require(publicModelsMissingPublicationTime.isEmpty()) {
                "Every qualified catalog model must record catalogPublishedAt before SDK or site " +
                    "publication: " + publicModelsMissingPublicationTime.sorted().joinToString(", ")
            }
        }
    }
publicEmbeddingQualifications.forEach { qualification ->
    val entry =
        catalogEntries.singleOrNull { it.id == qualification.modelId }
            ?: error("Embedding qualification references unknown catalog model: ${qualification.modelId}")
    require(entry.sha256 == qualification.artifactSha256) {
        "Embedding qualification SHA-256 does not match catalog model ${qualification.modelId}"
    }
    require(entry.sizeBytes == qualification.artifactSizeBytes) {
        "Embedding qualification size does not match catalog model ${qualification.modelId}"
    }
}
publicRerankingQualifications.forEach { qualification ->
    val entry =
        catalogEntries.singleOrNull { it.id == qualification.modelId }
            ?: error("Reranking qualification references unknown catalog model: ${qualification.modelId}")
    require(entry.sha256 == qualification.artifactSha256) {
        "Reranking qualification SHA-256 does not match catalog model ${qualification.modelId}"
    }
    require(entry.sizeBytes == qualification.artifactSizeBytes) {
        "Reranking qualification size does not match catalog model ${qualification.modelId}"
    }
    require(entry.backends[qualification.backend] == true) {
        "Reranking qualification backend is not advertised by ${qualification.modelId}"
    }
    require("reranking" in entry.capabilities) {
        "Reranking-qualified model must advertise the reranking capability: ${qualification.modelId}"
    }
}
publicDecisionQualifications.forEach { qualification ->
    val entry =
        catalogEntries.singleOrNull { it.id == qualification.modelId }
            ?: error("Decision qualification references unknown catalog model: ${qualification.modelId}")
    require(entry.sha256 == qualification.artifactSha256) {
        "Decision qualification SHA-256 does not match catalog model ${qualification.modelId}"
    }
    require(entry.sizeBytes == qualification.artifactSizeBytes) {
        "Decision qualification size does not match catalog model ${qualification.modelId}"
    }
    // `backends` says which decoder can execute the artifact, which for Laya is the pure-Java one.
    // It does NOT say the model can be opened as a text generator: ModelJars.openRuntime selects a
    // generative InferenceBackend from this same map, and PureJavaBackend dispatches bert and
    // nomic-bert, not modern-bert. That distinction is carried by the capability list -- a
    // typed-decision model declares no text-generation -- and openRuntime refuses on it.
    require(entry.backends[qualification.backend] == true) {
        "Decision qualification backend is not advertised by ${qualification.modelId}"
    }
    require("text-generation" !in entry.capabilities) {
        "A typed-decision model must not advertise text-generation: ${qualification.modelId}"
    }
    require("typed-decision" in entry.capabilities) {
        "Decision-qualified model must advertise the typed-decision capability: ${qualification.modelId}"
    }
    // The catalog's own feature flag and the qualification's tier are two independent claims about
    // the same fact. Letting them disagree is how a model ends up advertising a trustworthy
    // probability on the site while its evidence says the opposite.
    val advertisesUncalibrated = "decision-confidence-uncalibrated" in entry.features
    require(advertisesUncalibrated != qualification.exportsConfidenceQuality) {
        "Catalog feature decision-confidence-uncalibrated and qualification tier " +
            "${qualification.tier} disagree for ${qualification.modelId}"
    }
}
publicToolQualifications.forEach { qualification ->
    val entry =
        catalogEntries.singleOrNull { it.id == qualification.modelId }
            ?: error("Tool qualification references unknown catalog model: ${qualification.modelId}")
    require(entry.sha256 == qualification.artifactSha256) {
        "Tool qualification SHA-256 does not match catalog model ${qualification.modelId}"
    }
    require(entry.sizeBytes == qualification.artifactSizeBytes) {
        "Tool qualification size does not match catalog model ${qualification.modelId}"
    }
    require(entry.backends[qualification.backend] == true) {
        "Tool qualification backend is not advertised by ${qualification.modelId}"
    }
    require("tool-calling" in entry.capabilities) {
        "Tool-qualified model must advertise the tool-calling capability: ${qualification.modelId}"
    }
}
publicSpeechQualifications.forEach { qualification ->
    val entry =
        catalogEntries.singleOrNull { it.id == qualification.modelId }
            ?: error("Speech qualification references unknown catalog model: ${qualification.modelId}")
    require(entry.sha256 == qualification.artifactSha256) {
        "Speech qualification SHA-256 does not match catalog model ${qualification.modelId}"
    }
    require(entry.sizeBytes == qualification.artifactSizeBytes) {
        "Speech qualification size does not match catalog model ${qualification.modelId}"
    }
    require(entry.backends[qualification.backend] == true) {
        "Speech qualification backend is not advertised by ${qualification.modelId}"
    }
    require("text-to-speech" in entry.capabilities) {
        "Speech-qualified model must advertise text-to-speech: ${qualification.modelId}"
    }
}
val publicPerformanceProfiles = performanceProfiles.filter { it.modelId in publicModelIds }
val publicBenchmarkDocument =
    benchmarkDocument +
        (
            "inferenceComparisons" to
                inferenceComparisons.filter {
                    it.requiredString("modelId") in publicModelIds
                }
        )
val publicQualificationDocument =
    requireNotNull(ragQualifications).raw +
        mapOf(
            "entries" to publicQualifications.map(CatalogRagQualification::raw),
            "qualifiedModels" to publicQualifications.size,
            "rejectedModels" to 0,
        )

fun validateEvidence(value: Any?, context: String) {
    val evidence = value.stringKeyMap(context)
    val evidenceUri = URI.create(evidence.requiredString("url"))
    require(evidenceUri.scheme == "https") { "$context URL must use HTTPS" }
    require(evidence.requiredString("sha256").matches(Regex("[a-f0-9]{64}"))) {
        "$context SHA-256 must contain 64 lowercase hexadecimal characters"
    }
}

inferenceComparisons.forEach { comparison ->
    val id = comparison.requiredString("id")
    val model =
        catalogEntries.singleOrNull { it.id == comparison.requiredString("modelId") }
            ?: error("Unknown modelId in inference comparison $id")
    require(comparison.requiredString("artifactSha256") == model.sha256) {
        "Inference comparison SHA-256 does not match $id"
    }
    val engines = comparison["engines"].stringKeyMap("engines for $id")
    require(engines.keys == setOf("models", "llama.cpp", "ollama")) {
        "Inference comparison $id must contain models, llama.cpp, and ollama"
    }
    engines.forEach { (engine, rawMetrics) ->
        val metrics = rawMetrics.stringKeyMap("$id.$engine")
        if (engine == "models") {
            val backend = metrics.requiredString("backend")
            require(model.backends[backend] == true) {
                "Inference comparison $id uses unsupported Models backend $backend"
            }
        }
        listOf(
            "p95TtftMillis",
            "p95TpotMillis",
            "prefillTokensPerSecond",
            "decodeTokensPerSecond",
            "peakRssBytes",
        ).forEach { metric ->
            require((metrics[metric] as? Number)?.toDouble()?.let { it.isFinite() && it >= 0 } == true) {
                "$id.$engine.$metric must be finite and non-negative"
            }
        }
    }
    validateEvidence(comparison["evidence"], "evidence for $id")
}

ragRows.forEach { row ->
    val id = row.requiredString("id")
    row.optionalString("catalogModelId")?.let { modelId ->
        require(catalogEntries.any { it.id == modelId }) {
            "Unknown catalogModelId in RAG comparison $id: $modelId"
        }
    }
    listOf(
        "p95RetrievalMillis",
        "p95TtftMillis",
        "p95TpotMillis",
        "p95EndToEndMillis",
        "decodeTokensPerSecond",
    ).forEach { metric ->
        require((row[metric] as? Number)?.toDouble()?.let { it.isFinite() && it >= 0 } == true) {
            "$id.$metric must be finite and non-negative"
        }
    }
    listOf("strictQuality", "auditedSemanticQuality").forEach { metric ->
        require((row[metric] as? Number)?.toDouble()?.let { it in 0.0..1.0 } == true) {
            "$id.$metric must be between zero and one"
        }
    }
    require(row["dataEgress"] is Boolean) { "$id.dataEgress must be a boolean" }
    validateEvidence(row["evidence"], "evidence for $id")
}

ragQualifications?.let { qualifications ->
    Instant.parse(qualifications.generatedAt)
    require(qualifications.modelsRevision.matches(Regex("[0-9a-f]{40}"))) {
        "Qualification modelsRevision must be a 40-character Git commit"
    }
    require(qualifications.targetQualifiedModels > 0) {
        "Qualification targetQualifiedModels must be positive"
    }
    require(qualifications.policyVersion.isNotBlank()) {
        "Qualification policyVersion must not be blank"
    }
    qualifications.entries.forEach { qualification ->
        require(
            qualification.policyVersion == null ||
                qualification.policyVersion == qualifications.policyVersion ||
                qualification.policyVersion == PUBLISHER_RAG_POLICY_VERSION,
        ) {
            "Unsupported entry qualification policy for ${qualification.modelId}"
        }
        require(qualification.contextLength == null || qualification.contextLength > 0) {
            "Recorded qualification contextLength must be positive for ${qualification.modelId}"
        }
        if (qualification.policyVersion == PUBLISHER_RAG_POLICY_VERSION) {
            // One reviewed artifact per entry on this policy, not one artifact for the policy.
            // This was bound to Bonsai alone, which made the exceptional-comparator route
            // unusable by any second model. Mirrors PUBLISHER_REFERENCES in
            // tools/rag-publisher-reference-gate.mjs and RagPublisherReference in the models
            // repository; a change belongs in all three.
            val reviewed = PUBLISHER_RAG_REVIEWED_ARTIFACTS[qualification.modelId]
            require(reviewed != null) {
                "Publisher-reference policy has no reviewed artifact for ${qualification.modelId}"
            }
            require(
                qualification.artifactSha256 == reviewed!!.first &&
                    qualification.artifactSizeBytes == reviewed.second,
            ) {
                "Publisher-reference artifact differs from the reviewed one for ${qualification.modelId}"
            }
        }
        val model =
            catalogEntries.singleOrNull { it.id == qualification.modelId }
                ?: error("Unknown modelId in qualification: ${qualification.modelId}")
        require(qualification.artifactSha256 == model.sha256) {
            "Qualification SHA-256 does not match ${qualification.modelId}"
        }
        require(qualification.artifactSizeBytes == model.sizeBytes) {
            "Qualification size does not match ${qualification.modelId}"
        }
        require(model.backends[qualification.backend] == true) {
            "Qualification backend is not supported by ${qualification.modelId}: " +
                qualification.backend
        }
        require(qualification.artifactSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Qualification artifact SHA-256 is invalid for ${qualification.modelId}"
        }
        require(qualification.workload.matches(Regex("[a-z0-9_]+"))) {
            "Qualification workload is invalid for ${qualification.modelId}"
        }
        require(qualification.corpusSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Qualification corpus SHA-256 is invalid for ${qualification.modelId}"
        }
        require(qualification.promptTemplate.isNotBlank()) {
            "Qualification prompt template is missing for ${qualification.modelId}"
        }
        require(qualification.groundingPolicy.isNotBlank()) {
            "Qualification grounding policy is missing for ${qualification.modelId}"
        }
        require(qualification.reportSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Qualification report SHA-256 is invalid for ${qualification.modelId}"
        }
        require(isNormalizedRepositoryRelativePath(qualification.reportPath)) {
            "Qualification report must be a normalized repository-relative path: " +
                qualification.reportPath
        }
        require(qualification.attempts > 0) {
            "Qualification attempts must be positive for ${qualification.modelId}"
        }
        listOf(
            qualification.p95RetrievalMillis,
            qualification.p95TtftMillis,
            qualification.p95TpotMillis,
            qualification.p95EndToEndMillis,
            qualification.p50PrefillTokensPerSecond,
            qualification.p50DecodeTokensPerSecond,
        ).forEach { metric ->
            require(metric.isFinite() && metric >= 0) {
                "Qualification metrics must be finite and non-negative for " +
                    qualification.modelId
            }
        }
        listOf(
            qualification.correctAnswerRate,
            qualification.rawCorrectAnswerRate,
            qualification.abstentionAccuracy,
            qualification.modelAnswerRate,
            qualification.modelAnswerCorrectRate,
            qualification.extractiveFallbackRate,
        ).forEach { rate ->
            require(rate in 0.0..1.0) {
                "Qualification rates must be between zero and one for " +
                    qualification.modelId
            }
        }
        require(qualification.peakRssBytes > 0) {
            "Qualification peakRssBytes must be positive for ${qualification.modelId}"
        }
        require(qualification.environment.availableProcessors > 0) {
            "Qualification processor count must be positive for ${qualification.modelId}"
        }
        require(qualification.environment.totalMemoryBytes > 0) {
            "Qualification memory must be positive for ${qualification.modelId}"
        }
        require(qualification.environment.maxHeapBytes > 0) {
            "Qualification heap must be positive for ${qualification.modelId}"
        }
    }
}

toolQualifications?.let { qualifications ->
    Instant.parse(qualifications.generatedAt)
    require(qualifications.policyVersion == PRODUCTION_TOOL_POLICY_VERSION) {
        "Tool qualifications must use $PRODUCTION_TOOL_POLICY_VERSION"
    }
    require(qualifications.modelsRevision.matches(Regex("[0-9a-f]{40}"))) {
        "Tool qualification modelsRevision must be a 40-character Git commit"
    }
    require(qualifications.reportRevision.matches(Regex("[0-9a-f]{40}"))) {
        "Tool qualification reportRevision must be a 40-character Git commit"
    }
    qualifications.entries.forEach { qualification ->
        val model =
            catalogEntries.singleOrNull { it.id == qualification.modelId }
                ?: error("Unknown modelId in tool qualification: ${qualification.modelId}")
        require(qualification.artifactSha256 == model.sha256) {
            "Tool qualification SHA-256 does not match ${qualification.modelId}"
        }
        require(qualification.artifactSizeBytes == model.sizeBytes) {
            "Tool qualification size does not match ${qualification.modelId}"
        }
        require(!qualification.qualified || model.backends[qualification.backend] == true) {
            "Tool qualification backend is not supported by ${qualification.modelId}"
        }
        require(qualification.reportSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Tool qualification report SHA-256 is invalid for ${qualification.modelId}"
        }
        require(isNormalizedRepositoryRelativePath(qualification.reportPath)) {
            "Tool qualification report path is invalid for ${qualification.modelId}"
        }
        require(qualification.sourceRevision.matches(Regex("[0-9a-f]{40}"))) {
            "Tool qualification source revision is invalid for ${qualification.modelId}"
        }
        require(URI.create(qualification.sourceRepository).scheme == "https") {
            "Tool qualification source repository must use HTTPS"
        }
        require(qualification.attempts > 0 && qualification.passed in 0..qualification.attempts) {
            "Tool qualification attempt counts are invalid for ${qualification.modelId}"
        }
        listOf(
            qualification.structuredOutputRate,
            qualification.toolSelectionExactRate,
            qualification.schemaValidityRate,
            qualification.declaredArgumentsOnlyRate,
            qualification.expectedArgumentAccuracy,
            qualification.refusalAccuracy,
        ).forEach { rate ->
            require(rate in 0.0..1.0) {
                "Tool qualification rates must be between zero and one for " +
                    qualification.modelId
            }
        }
        require(qualification.p95EndToEndMillis.isFinite() && qualification.p95EndToEndMillis >= 0) {
            "Tool qualification latency is invalid for ${qualification.modelId}"
        }
        require(qualification.environment.availableProcessors > 0) {
            "Tool qualification processor count must be positive for ${qualification.modelId}"
        }
        require(qualification.environment.totalMemoryBytes > 0) {
            "Tool qualification memory must be positive for ${qualification.modelId}"
        }
        require(qualification.environment.maxHeapBytes > 0) {
            "Tool qualification heap must be positive for ${qualification.modelId}"
        }
    }
}

decisionQualifications?.let { qualifications ->
    require(qualifications.policyVersion == "decision-calibration-v2") {
        "Decision qualifications must use the decision-calibration-v2 policy, not " +
            qualifications.policyVersion
    }
    require(qualifications.modelsRevision.matches(Regex("[0-9a-f]{40}"))) {
        "Decision qualification modelsRevision must be a 40-character Git commit"
    }
    qualifications.entries.forEach { qualification ->
        val model =
            catalogEntries.singleOrNull { it.id == qualification.modelId }
                ?: error("Unknown modelId in decision qualification: ${qualification.modelId}")
        require(model.sha256 == qualification.artifactSha256) {
            "Decision qualification SHA-256 does not match ${qualification.modelId}"
        }
        require(model.sizeBytes == qualification.artifactSizeBytes) {
            "Decision qualification size does not match ${qualification.modelId}"
        }
        require(model.backends[qualification.backend] == true) {
            "Decision qualification backend is not supported by ${qualification.modelId}"
        }
        require(qualification.artifactSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Decision qualification artifact SHA-256 is invalid for ${qualification.modelId}"
        }
        require(qualification.reportSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Decision qualification report SHA-256 is invalid for ${qualification.modelId}"
        }
        require(
            qualification.reportPath.isNotBlank() &&
                !qualification.reportPath.startsWith("/") &&
                ".." !in qualification.reportPath,
        ) {
            "Decision qualification report path is invalid for ${qualification.modelId}"
        }
        require(qualification.cases > 0) {
            "Decision qualification cases must be positive for ${qualification.modelId}"
        }
        require(qualification.cohort.isNotBlank()) {
            "Decision qualification cohort must name the dataset for ${qualification.modelId}"
        }
        listOf(
            "chanceAccuracy" to qualification.chanceAccuracy,
            "accuracy" to qualification.accuracy,
        ).forEach { (name, value) ->
            require(value.isFinite() && value >= 0.0 && value <= 1.0) {
                "Decision $name must be a rate in [0, 1] for ${qualification.modelId}"
            }
        }
        // NaN is the legitimate reading for a cohort that measured no calibration; a negative or
        // infinite one is not.
        require(qualification.calibrationError.isNaN() || qualification.calibrationError >= 0.0) {
            "Decision calibrationError must be NaN or non-negative for ${qualification.modelId}"
        }
        require(qualification.uncalibratedBucketsExercised >= 0) {
            "Decision uncalibratedBucketsExercised must be non-negative for " +
                qualification.modelId
        }
    }
}

rerankingQualifications?.let { qualifications ->
    Instant.parse(qualifications.generatedAt)
    require(
        qualifications.policyVersion in
            setOf(
                "reranking-oracle-and-latency-v1",
                "reranking-reference-and-latency-v2",
                "reranking-exact-artifact-and-latency-v3",
            )
    ) {
        "Reranking qualifications must use a supported reference-and-latency policy"
    }
    require(qualifications.modelsRevision.matches(Regex("[0-9a-f]{40}"))) {
        "Reranking qualification modelsRevision must be a 40-character Git commit"
    }
    qualifications.entries.forEach { qualification ->
        val model =
            catalogEntries.singleOrNull { it.id == qualification.modelId }
                ?: error("Unknown modelId in reranking qualification: ${qualification.modelId}")
        val raw = qualification.raw
        require(qualification.artifactSha256 == model.sha256) {
            "Reranking qualification SHA-256 does not match ${qualification.modelId}"
        }
        require(qualification.artifactSizeBytes == model.sizeBytes) {
            "Reranking qualification size does not match ${qualification.modelId}"
        }
        if (model.files.isNotEmpty()) {
            require(
                qualification.artifactFiles.sortedBy(CatalogArtifactFile::path) ==
                    model.files.sortedBy(CatalogArtifactFile::path),
            ) {
                "Reranking qualification must bind the complete runtime file list for " +
                    qualification.modelId
            }
            val expectedBundleSha256 = artifactBundleSha256(model.files)
            require(
                qualification.artifactBundleSizeBytes ==
                    model.files.sumOf(CatalogArtifactFile::sizeBytes),
            ) {
                "Reranking qualification bundle size does not match " + qualification.modelId
            }
            require(qualification.artifactBundleSha256 == expectedBundleSha256) {
                "Reranking qualification bundle SHA-256 does not match " + qualification.modelId
            }
        } else {
            require(qualification.artifactFiles.isEmpty()) {
                "Single-file reranking qualification must not declare artifactFiles for " +
                    qualification.modelId
            }
            require(
                qualification.artifactBundleSizeBytes == null &&
                    qualification.artifactBundleSha256 == null,
            ) {
                "Single-file reranking qualification must not declare bundle metadata for " +
                    qualification.modelId
            }
        }
        require(model.backends[qualification.backend] == true) {
            "Reranking qualification backend is not supported by ${qualification.modelId}"
        }
        require(qualification.artifactSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Reranking qualification artifact SHA-256 is invalid for ${qualification.modelId}"
        }
        require(raw.requiredString("reportSha256").matches(Regex("[0-9a-f]{64}"))) {
            "Reranking qualification report SHA-256 is invalid for ${qualification.modelId}"
        }
        require(isNormalizedRepositoryRelativePath(qualification.reportPath)) {
            "Reranking qualification report path is invalid for ${qualification.modelId}"
        }
        require((raw["pairs"] as? Number)?.toInt()?.let { it > 0 } == true) {
            "Reranking qualification pairs must be positive for ${qualification.modelId}"
        }
        val maximumReferenceDelta =
            ((raw["maximumReferenceLogitDelta"] ?: raw["maximumOnnxLogitDelta"]) as? Number)
                ?.toDouble()
        val maximumArtifactDelta =
            ((raw["maximumSameArtifactReferenceLogitDelta"]
                    ?: raw["maximumSameArtifactOracleLogitDelta"]) as? Number)
                ?.toDouble()
        val primaryReferenceKind =
            raw.optionalString("primaryReferenceKind")
                ?: if (qualifications.policyVersion == "reranking-oracle-and-latency-v1") {
                    "source-artifact"
                } else {
                    error(
                        "Reranking qualification primaryReferenceKind is required for " +
                            qualification.modelId,
                    )
                }
        require(primaryReferenceKind in setOf("exact-artifact", "source-artifact")) {
            "Reranking qualification primaryReferenceKind is invalid for " +
                qualification.modelId
        }
        val referenceBackends = raw["oracleBackends"].stringMap("oracleBackends")
        require(referenceBackends["primary"]?.isNotBlank() == true) {
            "Reranking qualification primary reference backend is required for " +
                qualification.modelId
        }
        if (primaryReferenceKind == "source-artifact") {
            require(referenceBackends["sameArtifact"]?.isNotBlank() == true) {
                "A source-artifact primary requires a same-artifact reference backend for " +
                    qualification.modelId
            }
            require(maximumArtifactDelta != null) {
                "A source-artifact primary requires a same-artifact logit delta for " +
                    qualification.modelId
            }
        }
        val medianColdLoad = (raw["medianColdLoadMillis"] as? Number)?.toDouble()
        val maximumPairP95 = (raw["maximumPairP95Millis"] as? Number)?.toDouble()
        val maximumBatchP95 = (raw["maximumBatchP95Millis"] as? Number)?.toDouble()
        val throughput = (raw["medianBatchDocumentsPerSecond"] as? Number)?.toDouble()
        listOf(
            maximumReferenceDelta,
            medianColdLoad,
            maximumPairP95,
            maximumBatchP95,
            throughput,
        ).forEach { metric ->
            require(metric?.let { it.isFinite() && it >= 0.0 } == true) {
                "Reranking metrics must be finite and non-negative for ${qualification.modelId}"
            }
        }
        maximumArtifactDelta?.let { metric ->
            require(metric.isFinite() && metric >= 0.0) {
                "Optional reranking comparator delta must be finite and non-negative for " +
                    qualification.modelId
            }
        }
        if (qualification.qualified) {
            require(maximumReferenceDelta!! <= 0.15) {
                "Qualified reranker exceeds the reference logit-delta gate: ${qualification.modelId}"
            }
            val exactArtifactDelta =
                if (primaryReferenceKind == "exact-artifact") {
                    maximumReferenceDelta
                } else {
                    requireNotNull(maximumArtifactDelta)
                }
            require(exactArtifactDelta <= 0.05) {
                "Qualified reranker exceeds the exact-artifact logit-delta gate: ${qualification.modelId}"
            }
            require(raw["topKOrderExact"] == true) {
                "Qualified reranker must preserve exact top-k order: ${qualification.modelId}"
            }
            require(medianColdLoad!! <= 5_000.0 && maximumPairP95!! <= 250.0 && maximumBatchP95!! <= 1_200.0) {
                "Qualified reranker exceeds its controlled latency envelope: ${qualification.modelId}"
            }
        }
    }
}

speechQualifications?.let { qualifications ->
    Instant.parse(qualifications.generatedAt)
    require(qualifications.policyVersion == "speech-oracle-streaming-latency-v1") {
        "Speech qualifications must use speech-oracle-streaming-latency-v1"
    }
    require(qualifications.modelsRevision.matches(Regex("[0-9a-f]{40}"))) {
        "Speech qualification modelsRevision must be a 40-character Git commit"
    }
    qualifications.entries.forEach { qualification ->
        val model =
            catalogEntries.singleOrNull { it.id == qualification.modelId }
                ?: error("Unknown modelId in speech qualification: ${qualification.modelId}")
        require(qualification.artifactSha256 == model.sha256) {
            "Speech qualification SHA-256 does not match ${qualification.modelId}"
        }
        require(qualification.artifactSizeBytes == model.sizeBytes) {
            "Speech qualification size does not match ${qualification.modelId}"
        }
        require(!qualification.qualified || model.backends[qualification.backend] == true) {
            "Speech qualification backend is not supported by ${qualification.modelId}"
        }
        require(qualification.artifactSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Speech qualification artifact SHA-256 is invalid for ${qualification.modelId}"
        }
        require(qualification.reportSha256.matches(Regex("[0-9a-f]{64}"))) {
            "Speech qualification report SHA-256 is invalid for ${qualification.modelId}"
        }
        require(isNormalizedRepositoryRelativePath(qualification.reportPath)) {
            "Speech qualification report path is invalid for ${qualification.modelId}"
        }
        require(qualification.probes > 0 && qualification.trials >= 3) {
            "Speech qualification evidence counts are invalid for ${qualification.modelId}"
        }
        require(qualification.minimumPcmCosine in 0.0..1.0) {
            "Speech qualification PCM cosine is invalid for ${qualification.modelId}"
        }
        require(qualification.minimumSignalToDifferenceDb.isFinite()) {
            "Speech qualification signal-to-difference ratio is invalid for ${qualification.modelId}"
        }
        require(qualification.sampleRate >= 8_000 && qualification.channels > 0) {
            "Speech qualification audio shape is invalid for ${qualification.modelId}"
        }
        require(
            qualification.p95RealTimeFactor.isFinite() &&
                qualification.p95RealTimeFactor >= 0.0 &&
                qualification.p95TimeToFirstAudioMillis.isFinite() &&
                qualification.p95TimeToFirstAudioMillis >= 0.0,
        ) {
            "Speech qualification latency is invalid for ${qualification.modelId}"
        }
        require(qualification.peakRssBytes > 0) {
            "Speech qualification peakRssBytes must be positive for ${qualification.modelId}"
        }
        if (qualification.qualified) {
            require(qualification.minimumPcmCosine >= 0.995) {
                "Qualified speech model misses the PCM cosine gate: ${qualification.modelId}"
            }
            require(qualification.minimumSignalToDifferenceDb >= 20.0) {
                "Qualified speech model misses the SDR gate: ${qualification.modelId}"
            }
            require(qualification.p95RealTimeFactor <= 2.0) {
                "Qualified speech model misses the real-time-factor gate: ${qualification.modelId}"
            }
            require(qualification.p95TimeToFirstAudioMillis <= 2_000.0) {
                "Qualified speech model misses the time-to-first-audio gate: ${qualification.modelId}"
            }
            require(qualification.streaming && qualification.firstAudioBeforeCompletion) {
                "Qualified speech model must stream audio before completion: ${qualification.modelId}"
            }
        }
    }
}

performanceProfiles.forEach { profile ->
    require(profile.id.matches(Regex("[a-z0-9][a-z0-9_-]*"))) {
        "Invalid performance profile id: ${profile.id}"
    }
    val model = catalogEntries.singleOrNull { it.id == profile.modelId }
        ?: error("Unknown modelId in performance profile ${profile.id}: ${profile.modelId}")
    require(profile.markerCoordinate == model.markerCoordinate) {
        "Performance profile coordinate does not match ${profile.modelId}"
    }
    require(profile.artifactSha256 == model.sha256) {
        "Performance profile SHA-256 does not match ${profile.modelId}"
    }
    require(model.backends[profile.backend] == true) {
        "Performance profile backend is not supported by ${profile.modelId}: ${profile.backend}"
    }
    require(profile.selector.isNotEmpty()) { "Performance selector must not be empty: ${profile.id}" }
    require(profile.recommendations.isNotEmpty() || profile.javaLaunch != null) {
        "Performance recommendations and javaLaunch must not both be empty: ${profile.id}"
    }
    profile.javaLaunch?.let { launch ->
        require(launch.javaFeature > 0) {
            "javaLaunch.javaFeature must be positive: ${profile.id}"
        }
        require(launch.jvmArguments.distinct().size == launch.jvmArguments.size) {
            "javaLaunch.jvmArguments must not contain duplicates: ${profile.id}"
        }
        require(launch.jvmArguments.all { it.startsWith("-") }) {
            "javaLaunch.jvmArguments must contain JVM options: ${profile.id}"
        }
        require(profile.selector["java-feature"] == launch.javaFeature.toString()) {
            "javaLaunch.javaFeature must match selector.java-feature: ${profile.id}"
        }
        require(profile.selector["compiler"].equals(launch.runtime, ignoreCase = true)) {
            "javaLaunch.runtime must match selector.compiler: ${profile.id}"
        }
    }
    require(profile.evidence.warmups >= 0 && profile.evidence.trials > 0) {
        "Performance trial counts are invalid: ${profile.id}"
    }
    require(profile.evidence.generatedTokens > 0) {
        "Performance generatedTokens must be positive: ${profile.id}"
    }
    require(profile.evidence.baselineMetrics.isNotEmpty()) {
        "Baseline metrics must not be empty: ${profile.id}"
    }
    require(profile.evidence.candidateMetrics.isNotEmpty()) {
        "Candidate metrics must not be empty: ${profile.id}"
    }
    require(
        (profile.evidence.baselineMetrics.values + profile.evidence.candidateMetrics.values)
            .all { it.isFinite() && it >= 0.0 },
    ) {
        "Performance metrics must be finite and non-negative: ${profile.id}"
    }
    Instant.parse(profile.evidence.measuredAt)
}

catalogEntries.forEach { entry ->
    require(entry.id.matches(Regex("[a-z0-9_]+"))) { "Invalid catalog id: ${entry.id}" }
    require(entry.modelVersion.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+(?:[-+][A-Za-z0-9._-]+)?"))) {
        "modelVersion must be semver-like for ${entry.id}: ${entry.modelVersion}"
    }
    require(entry.markerVersion.startsWith(entry.modelVersion + "-")) {
        "Marker version must start with modelVersion for ${entry.id}: ${entry.markerVersion}"
    }
    require(entry.revision.matches(Regex("[0-9a-f]{40}"))) {
        "revision must be a 40-character Git commit for ${entry.id}"
    }
    require(entry.sha256.matches(Regex("[0-9a-f]{64}"))) {
        "sha256 must be lowercase hexadecimal for ${entry.id}"
    }
    require(entry.sizeBytes > 0) { "sizeBytes must be positive for ${entry.id}" }
    entry.dimensions?.let { dimensions ->
        require(dimensions.parameterCount > 0) { "parameterCount must be positive for ${entry.id}" }
        require(dimensions.contextLength > 0) { "contextLength must be positive for ${entry.id}" }
        require(dimensions.embeddingLength > 0) { "embeddingLength must be positive for ${entry.id}" }
        require(dimensions.blockCount > 0) { "blockCount must be positive for ${entry.id}" }
        require(dimensions.attentionHeadCount > 0) {
            "attentionHeadCount must be positive for ${entry.id}"
        }
        require(dimensions.attentionBlockCount in 1..dimensions.blockCount) {
            "attentionBlockCount must be between 1 and blockCount for ${entry.id}"
        }
    }
    if (entry.format == "gguf") {
        requireNotNull(entry.dimensions) { "GGUF dimensions are required for ${entry.id}" }
    }
    require(URI.create(entry.sourceUri).scheme == "https") {
        "sourceUri must use HTTPS for ${entry.id}"
    }
    val download = URI.create(entry.downloadUri)
    require(download.scheme == "https") { "downloadUri must use HTTPS for ${entry.id}" }
    if (entry.sourceId.startsWith("hf://")) {
        require(entry.sourceId.matches(Regex("hf://[A-Za-z0-9][A-Za-z0-9._-]*/[A-Za-z0-9][A-Za-z0-9._-]*"))) {
            "Invalid Hugging Face sourceId for ${entry.id}: ${entry.sourceId}"
        }
        val repository = entry.sourceId.removePrefix("hf://")
        require(entry.sourceUri == "https://huggingface.co/$repository") {
            "Hugging Face sourceUri does not match sourceId for ${entry.id}"
        }
        require(download.host == "huggingface.co") {
            "Hugging Face downloads must use huggingface.co for ${entry.id}"
        }
        require(download.path.startsWith("/$repository/resolve/${entry.revision}/")) {
            "Hugging Face download path does not match sourceId and revision for ${entry.id}"
        }
        require(entry.license != "NOASSERTION") {
            "Hugging Face license must be resolved before publication for ${entry.id}"
        }
    }
    if (entry.sourceId.startsWith("gh://")) {
        // A bundle we package ourselves and publish as an immutable GitHub release under the
        // ModelJars organization. The revision is the commit the release tag points to; the
        // per-file hashes bound below are what the installer verifies after download.
        require(entry.sourceId.matches(Regex("gh://ModelJars/[A-Za-z0-9][A-Za-z0-9._-]*"))) {
            "Invalid GitHub sourceId for ${entry.id}: ${entry.sourceId}"
        }
        val repository = entry.sourceId.removePrefix("gh://")
        require(entry.sourceUri == "https://github.com/$repository") {
            "GitHub sourceUri does not match sourceId for ${entry.id}"
        }
        require(download.host == "github.com") {
            "GitHub release downloads must use github.com for ${entry.id}"
        }
        require(
            download.path.matches(Regex("/$repository/releases/download/[A-Za-z0-9][A-Za-z0-9._-]*/[^/]+")),
        ) {
            "GitHub release download path does not match sourceId for ${entry.id}"
        }
        require(entry.revision.matches(Regex("[0-9a-f]{40}"))) {
            "GitHub release revision must be the tagged commit for ${entry.id}"
        }
        require(entry.files.isNotEmpty()) {
            "GitHub release bundles must bind every file for ${entry.id}"
        }
    }
    entry.licenseUri?.let { licenseUri ->
        require(URI.create(licenseUri).scheme == "https") {
            "licenseUri must use HTTPS for ${entry.id}"
        }
    }
    require(entry.packaging in setOf("external", "classpath")) {
        "packaging must be external or classpath for ${entry.id}"
    }
    if (entry.packaging == "external") {
        require(entry.classpathResource == null) {
            "External entry must not declare classpathResource for ${entry.id}"
        }
        requireNotNull(entry.localPath) { "External entry must declare localPath for ${entry.id}" }
        if (!entry.sourceId.startsWith("gh://")) {
            require(download.path.contains("/resolve/${entry.revision}/")) {
                "downloadUri must pin revision ${entry.revision} for ${entry.id}"
            }
        }
        require(entry.localPath.substringAfterLast('/') == download.path.substringAfterLast('/')) {
            "localPath and downloadUri filenames differ for ${entry.id}"
        }
    } else {
        val resource = requireNotNull(entry.classpathResource) {
            "Classpath entry must declare classpathResource for ${entry.id}"
        }
        require(entry.localPath == null) {
            "Classpath entry must not declare localPath for ${entry.id}"
        }
        require(resource.startsWith("META-INF/modeljars/models/${entry.id}/")) {
            "classpathResource must be namespaced by catalog ID for ${entry.id}"
        }
        require(download.path.contains("/${entry.revision}/")) {
            "downloadUri must pin revision ${entry.revision} for ${entry.id}"
        }
        require(entry.sizeBytes <= 10L * 1024L * 1024L) {
            "Classpath payload exceeds the 10 MiB catalog limit for ${entry.id}"
        }
    }
    require(entry.capabilities.isNotEmpty()) { "capabilities must not be empty for ${entry.id}" }
    require(entry.domains.isNotEmpty()) { "domains must not be empty for ${entry.id}" }
    require("code" !in entry.domains) {
        "Use the canonical 'coding' domain instead of 'code' for ${entry.id}"
    }
    require(entry.backends.values.any { it }) { "At least one backend must support ${entry.id}" }
    if (entry.files.isNotEmpty()) {
        require(entry.features.contains("multi-file-artifact")) {
            "Multi-file entries must advertise multi-file-artifact for ${entry.id}"
        }
        require(entry.files.size > 1) {
            "Multi-file entries must bind at least two files for ${entry.id}"
        }
        require(
            entry.files.any { file ->
                file.sha256 == entry.sha256 && file.sizeBytes == entry.sizeBytes
            },
        ) {
            "One artifact file must match the primary SHA-256 and size for ${entry.id}"
        }
    }
    if (entry.format == "wordtour-v1") {
        require(entry.packaging == "classpath") { "WordTour payload must be bundled for ${entry.id}" }
        require(entry.topology == "cycle") { "WordTour topology must be cycle for ${entry.id}" }
        require((entry.vocabularySize ?: 0) > 0) {
            "WordTour vocabularySize must be positive for ${entry.id}"
        }
        require(entry.backends["semantic-order"] == true) {
            "WordTour must support the semantic-order backend for ${entry.id}"
        }
        require(entry.capabilities.contains("semantic-neighbors")) {
            "WordTour must advertise semantic-neighbors for ${entry.id}"
        }
    }
}

fun sha256(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

fun sha256(path: Path): String {
    val digest = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(digest.digest())
}

fun payloadMatches(entry: CatalogEntry, path: Path): Boolean =
    Files.isRegularFile(path) &&
        Files.size(path) == entry.sizeBytes &&
        sha256(path) == entry.sha256

fun downloadPayload(entry: CatalogEntry, output: Path) {
    Files.createDirectories(output.parent)
    if (payloadMatches(entry, output)) return

    val temporary = output.resolveSibling("${output.fileName}.part")
    try {
        URI.create(entry.downloadUri).toURL().openConnection().apply {
            connectTimeout = 30_000
            readTimeout = 60_000
        }.getInputStream().use { input ->
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING)
        }
        require(Files.size(temporary) == entry.sizeBytes) {
            "Payload size mismatch for ${entry.id}: expected ${entry.sizeBytes}, " +
                "got ${Files.size(temporary)}"
        }
        require(sha256(temporary) == entry.sha256) { "Payload SHA-256 mismatch for ${entry.id}" }
        Files.move(temporary, output, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

fun verifySemanticOrderPayload(entry: CatalogEntry, payload: ByteArray) {
    val text =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(payload))
            .toString()
    val rawLines = text.split('\n')
    val lines = if (rawLines.lastOrNull().isNullOrEmpty()) rawLines.dropLast(1) else rawLines
    val terms = lines.map { it.removeSuffix("\r") }
    require(terms.size == entry.vocabularySize) {
        "Vocabulary size mismatch for ${entry.id}: expected ${entry.vocabularySize}, " +
            "got ${terms.size}"
    }
    require(terms.none(String::isBlank)) { "Blank semantic-order term in ${entry.id}" }
    require(terms.toSet().size == terms.size) { "Duplicate semantic-order term in ${entry.id}" }
}

fun fetchHuggingFaceRevision(repository: String, revision: String): Map<String, Any?> {
    val endpoint =
        URI.create("https://huggingface.co/api/models/$repository/revision/$revision?blobs=true")
    var lastFailure: Exception? = null

    repeat(3) { attempt ->
        try {
            val connection = endpoint.toURL().openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("User-Agent", "ModelJars-Catalog-Verifier/0.1")
            authorizeHuggingFace(connection, endpoint)
            try {
                val status = connection.responseCode
                if (status != HttpURLConnection.HTTP_OK) {
                    val detail =
                        connection.errorStream
                            ?.bufferedReader(StandardCharsets.UTF_8)
                            ?.use { it.readText().take(500) }
                            .orEmpty()
                    error("Hugging Face returned HTTP $status for $repository@$revision: $detail")
                }
                return JsonSlurper()
                    .parse(connection.inputStream.bufferedReader(StandardCharsets.UTF_8))
                    .stringKeyMap("Hugging Face metadata for $repository@$revision")
            } finally {
                connection.disconnect()
            }
        } catch (failure: Exception) {
            lastFailure = failure
            if (attempt < 2) {
                Thread.sleep(250L * (attempt + 1))
            }
        }
    }

    throw IllegalStateException(
        "Unable to verify Hugging Face metadata for $repository@$revision",
        lastFailure,
    )
}

fun fetchPinnedSha256(uri: URI, expectedSize: Long): String {
    require(expectedSize <= 16L * 1024L * 1024L) {
        "Refusing to hash non-LFS artifact larger than 16 MiB: $uri"
    }
    val connection = uri.toURL().openConnection() as HttpURLConnection
    connection.requestMethod = "GET"
    connection.connectTimeout = 30_000
    connection.readTimeout = 60_000
    connection.setRequestProperty("Accept-Encoding", "identity")
    connection.setRequestProperty("User-Agent", "ModelJars-Catalog-Verifier/0.1")
    authorizeHuggingFace(connection, uri)
    try {
        require(connection.responseCode == HttpURLConnection.HTTP_OK) {
            "Hugging Face returned HTTP ${connection.responseCode} for $uri"
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var received = 0L
        connection.inputStream.use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
                received += count
            }
        }
        require(received == expectedSize) {
            "Size mismatch for $uri: expected=$expectedSize, received=$received"
        }
        return HexFormat.of().formatHex(digest.digest())
    } finally {
        connection.disconnect()
    }
}

fun authorizeHuggingFace(connection: HttpURLConnection, uri: URI) {
    if (!uri.scheme.equals("https", ignoreCase = true) ||
        !uri.host.equals("huggingface.co", ignoreCase = true)
    ) {
        return
    }
    val token =
        sequenceOf(System.getenv("HF_TOKEN"), System.getenv("HUGGING_FACE_HUB_TOKEN"))
            .firstOrNull { !it.isNullOrBlank() }
            ?.trim()
            ?: return
    if ('\r' in token || '\n' in token) return
    connection.setRequestProperty("Authorization", "Bearer $token")
}

fun verifyHuggingFaceRevision(entries: List<CatalogEntry>) {
    val first = entries.first()
    val repository = first.sourceId.removePrefix("hf://")
    val metadata = fetchHuggingFaceRevision(repository, first.revision)
    require(metadata.requiredString("sha") == first.revision) {
        "Hugging Face resolved an unexpected revision for $repository"
    }
    val siblings =
        ((metadata["siblings"] as? List<*>) ?: error("Missing siblings for $repository"))
            .associate { value ->
                val sibling = value.stringKeyMap("Hugging Face sibling for $repository")
                sibling.requiredString("rfilename") to sibling
            }

    entries.forEach { entry ->
        data class Artifact(val path: String, val sha256: String, val sizeBytes: Long, val uri: URI)

        val primaryPath =
            URI.create(entry.downloadUri).path.substringAfter("/resolve/${entry.revision}/")
        val primaryFile =
            entry.files.firstOrNull {
                it.sha256 == entry.sha256 && it.sizeBytes == entry.sizeBytes
            }
        val artifacts =
            if (entry.files.isEmpty()) {
                listOf(Artifact(primaryPath, entry.sha256, entry.sizeBytes, URI.create(entry.downloadUri)))
            } else {
                val primary = requireNotNull(primaryFile) {
                    "Multi-file entry has no primary artifact: ${entry.id}"
                }
                val downloadBase = entry.downloadUri.removeSuffix(primary.path)
                entry.files.map { file ->
                    Artifact(
                        file.path,
                        file.sha256,
                        file.sizeBytes,
                        URI.create(downloadBase + file.path),
                    )
                }
            }

        artifacts.forEach { artifact ->
            val sibling =
                siblings[artifact.path]
                    ?: error("Missing ${artifact.path} at $repository@${entry.revision}")
            val lfs =
                (sibling["lfs"] as? Map<*, *>)
                    ?.map { (key, value) -> key.toString() to value }
                    ?.toMap()
            val remoteSize =
                (lfs?.get("size") as? Number)?.toLong()
                    ?: (sibling["size"] as? Number)?.toLong()
                    ?: error("Missing size for $repository/${artifact.path}")
            require(remoteSize == artifact.sizeBytes) {
                "Size mismatch for $repository/${artifact.path}: " +
                    "catalog=${artifact.sizeBytes}, remote=$remoteSize"
            }
            val remoteSha256 =
                lfs?.get("sha256") as? String ?: fetchPinnedSha256(artifact.uri, remoteSize)
            require(remoteSha256 == artifact.sha256) {
                "SHA-256 mismatch for $repository/${artifact.path}"
            }
        }
    }
}

allprojects {
    group = "org.modeljars"
    version =
        providers
            .gradleProperty("modeljarsVersion")
            .orElse("0.1.39-SNAPSHOT")
            .get()
}

val releaseDependencyPolicy = JsonSlurper().parse(file("gradle/dependency-policy.json")) as Map<*, *>
val sharedJacksonVersion = releaseDependencyPolicy["jacksonBom"] as String

val modelsVersion = providers.gradleProperty("modelsVersion").get()
val springAiVersion = providers.gradleProperty("springAiVersion").get()
val springBootVersion = providers.gradleProperty("springBootVersion").get()

val apacheLicenseHeader =
    """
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
    """.trimIndent()

val githubPreviewVersionPattern =
    Regex("""\d+\.\d+\.\d+-preview\.\d+\.\d+\.[0-9a-f]{12}""")
val stableCliVersionPattern = Regex("""\d+\.\d+\.\d+""")

val verifyReadmeVersions =
    tasks.register("verifyReadmeVersions") {
        group = "verification"
        description = "Verify README dependency snippets use dynamic version properties"

        val readmeFile = file("README.md")
        inputs.file(readmeFile)

        doLast {
            val readme = readmeFile.readText()
            val hardcodedModelJarsCoordinate =
                Regex("""org\.modeljars:modeljars:\d+\.\d+\.\d+(?:[-+][A-Za-z0-9._-]+)?""")
            require(!hardcodedModelJarsCoordinate.containsMatchIn(readme)) {
                "README must use the modeljarsVersion property in dependency snippets"
            }
            val hardcodedModelsCoordinate =
                Regex(
                    """com\.integrallis:models(?:-[A-Za-z0-9.-]+)?:\d+\.\d+\.\d+""" +
                        """(?:[-+][A-Za-z0-9._-]+)?"""
                )
            require(!hardcodedModelsCoordinate.containsMatchIn(readme)) {
                "README must use the modelsVersion property for Models dependency snippets"
            }
            require("\$modeljarsVersion" in readme) {
                "README dependency snippets must pull the ModelJars version from modeljarsVersion"
            }
            require("\$modelsVersion" in readme) {
                "README dependency snippets must pull the Models version from modelsVersion"
            }
        }
    }

subprojects {
    apply(plugin = "java-library")
    apply(plugin = "maven-publish")
    apply(plugin = "signing")
    apply(plugin = "com.diffplug.spotless")

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(21)
        }
        withJavadocJar()
        withSourcesJar()
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-parameters", "-Xlint:all", "-Werror"))
    }

    tasks.withType<Javadoc>().configureEach {
        (options as StandardJavadocDocletOptions).apply {
            addBooleanOption("Werror", true)
            addStringOption("Xmaxwarns", "1000")
        }
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }

    configure<com.diffplug.gradle.spotless.SpotlessExtension> {
        java {
            target("src/**/*.java")
            googleJavaFormat("1.35.0")
            removeUnusedImports()
            trimTrailingWhitespace()
            endWithNewline()
            licenseHeader(apacheLicenseHeader)
        }
    }

    tasks.withType<Jar>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

    dependencies {
        testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
    }

    publishing {
        repositories {
            maven {
                name = "releaseBundle"
                url = rootProject.layout.buildDirectory.dir("central-repository").get().asFile.toURI()
            }
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/modeljars/modeljars")
                credentials {
                    username = System.getenv("GITHUB_ACTOR")
                    password = System.getenv("GITHUB_TOKEN")
                }
            }
        }
        publications {
            create<MavenPublication>("maven") {
                from(components["java"])
                pom {
                    name.set(
                        provider { if (project.name == "modeljars") "ModelJars" else project.name },
                    )
                    description.set(
                        provider {
                            project.description
                                ?: "ModelJars marker metadata for JVM model resolution"
                        },
                    )
                    url.set("https://modeljars.org")
                    licenses {
                        license {
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        }
                    }
                    developers {
                        developer {
                            id.set("modeljars-maintainers")
                            name.set("ModelJars maintainers")
                            organization.set("ModelJars")
                            organizationUrl.set("https://modeljars.org")
                        }
                    }
                    scm {
                        connection.set("scm:git:https://github.com/ModelJars/modeljars.git")
                        developerConnection.set("scm:git:ssh://git@github.com/ModelJars/modeljars.git")
                        url.set("https://github.com/ModelJars/modeljars")
                    }
                }
            }
        }
    }

    tasks.withType<PublishToMavenRepository>().configureEach {
        if (name.endsWith("ToGitHubPackagesRepository")) {
            val isModelMarker = name.startsWith("publishMarker")
            enabled =
                isModelMarker ||
                name == "publishMavenPublicationToGitHubPackagesRepository"
            if (enabled && !isModelMarker) {
                doFirst {
                    val publishedVersion = project.version.toString()
                    val isStableCliRelease =
                        project.name == "modeljars-cli" &&
                            publishedVersion.matches(stableCliVersionPattern)
                    require(
                        publishedVersion.matches(githubPreviewVersionPattern) ||
                            isStableCliRelease,
                    ) {
                        "GitHub Packages requires an immutable preview version, or a stable " +
                            "modeljars-cli MAJOR.MINOR.PATCH release"
                    }
                }
            }
        }
    }
}

project(":modeljars-core") {
    description = "Core ModelJars registry, locator, and verified installer APIs"

    val candidateTestResources =
        layout.buildDirectory.dir("generated/resources/candidate-test")
    val candidateTestRegistry =
        candidateTestResources.map { it.file("META-INF/modeljars/registry.properties") }
    val candidateTestMetadata =
        candidateTestResources.map { it.file("META-INF/modeljars/catalog.json") }
    val candidateTestPerformanceRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/performance-v1.properties")
        }
    val candidateTestPerformanceMetadata =
        candidateTestResources.map { it.file("META-INF/modeljars/performance-v1.json") }
    val candidateTestBenchmarkMetadata =
        candidateTestResources.map { it.file("META-INF/modeljars/benchmarks-v2.json") }
    val candidateTestQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/qualifications-v1.properties")
        }
    val candidateTestQualificationMetadata =
        candidateTestResources.map {
            it.file("META-INF/modeljars/qualifications-v1.json")
        }
    val candidateTestToolQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/tool-qualifications-v1.properties")
        }
    val candidateTestEmbeddingQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/embedding-qualifications-v1.properties")
        }
    val candidateTestRerankingQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/reranking-qualifications-v1.properties")
        }
    val candidateTestDecisionQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/decision-qualifications-v1.properties")
        }
    val candidateTestClassificationQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/classification-qualifications-v2.properties")
        }
    val candidateTestVisionQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/vision-qualifications-v1.properties")
        }
    val candidateTestSpeechQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/speech-qualifications-v1.properties")
        }
    val candidateTestComponentQualificationRegistry =
        candidateTestResources.map {
            it.file("META-INF/modeljars/component-qualifications-v1.properties")
        }
    val candidateTestPayloadTasks =
        catalogEntries
            .filter { it.packaging == "classpath" }
            .map { entry ->
                val resource = requireNotNull(entry.classpathResource)
                val payload = candidateTestResources.map { it.file(resource) }
                tasks.register("prepareCandidateTestPayload${taskSuffix(entry.id)}") {
                    inputs.property("downloadUri", entry.downloadUri)
                    inputs.property("sha256", entry.sha256)
                    inputs.property("sizeBytes", entry.sizeBytes)
                    outputs.file(payload)
                    doLast {
                        downloadPayload(entry, payload.get().asFile.toPath())
                    }
                }
            }
    val generateCandidateTestCatalog =
        tasks.register("generateCandidateTestCatalog") {
            inputs.file(rootProject.file("catalog/models.json"))
            inputs.file(rootProject.file("catalog/performance-profiles.json"))
            inputs.file(rootProject.file("catalog/benchmarks.json"))
            inputs.file(qualificationCatalogFile)
            if (embeddingQualificationCatalogFile.isFile) {
                inputs.file(embeddingQualificationCatalogFile)
            }
            if (rerankingQualificationCatalogFile.isFile) {
                inputs.file(rerankingQualificationCatalogFile)
            }
            if (decisionQualificationCatalogFile.isFile) {
                inputs.file(decisionQualificationCatalogFile)
                inputs.files(classificationQualificationCatalogFile, rootProject.file("tools/classification-build-metadata.mjs"), rootProject.file("tools/classification-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
            }
            inputs.files(visionQualificationCatalogFile, rootProject.file("tools/vision-build-metadata.mjs"), rootProject.file("tools/vision-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
            if (toolQualificationCatalogFile.isFile) {
                inputs.file(toolQualificationCatalogFile)
            }
            if (speechQualificationCatalogFile.isFile) {
                inputs.file(speechQualificationCatalogFile)
            }
            if (componentQualificationCatalogFile.isFile) {
                inputs.file(componentQualificationCatalogFile)
            }
            outputs.files(
                candidateTestRegistry,
                candidateTestMetadata,
                candidateTestPerformanceRegistry,
                candidateTestPerformanceMetadata,
                candidateTestBenchmarkMetadata,
                candidateTestQualificationRegistry,
                candidateTestQualificationMetadata,
                candidateTestToolQualificationRegistry,
                candidateTestEmbeddingQualificationRegistry,
                candidateTestRerankingQualificationRegistry,
                candidateTestDecisionQualificationRegistry,
                candidateTestClassificationQualificationRegistry,
                candidateTestVisionQualificationRegistry,
                candidateTestSpeechQualificationRegistry,
                candidateTestComponentQualificationRegistry,
            )
            doLast {
                val qualifications = requireNotNull(ragQualifications)
                val registry = candidateTestRegistry.get().asFile
                registry.parentFile.mkdirs()
                registry.writeText(
                    catalogEntries.joinToString("\n") {
                        it.registryProperties().trimEnd()
                    } + "\n",
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(
                        JsonOutput.toJson(
                            catalogEntries.map { entry ->
                                entry.raw +
                                    ("performanceProfiles" to
                                        performanceProfiles
                                            .filter { it.modelId == entry.id }
                                            .map(CatalogPerformanceProfile::raw)) +
                                    ("ragQualifications" to
                                        qualifications.entries
                                            .filter { it.modelId == entry.id }
                                            .map { it.siteMetadata(qualifications) }) +
                                    ("embeddingQualifications" to
                                        embeddingQualifications?.entries
                                            ?.filter { it.modelId == entry.id }
                                            ?.map { it.siteMetadata(embeddingQualifications) }
                                            .orEmpty()) +
                                    ("rerankingQualifications" to
                                        rerankingQualifications?.entries
                                            ?.filter { it.modelId == entry.id }
                                            ?.map { it.siteMetadata(rerankingQualifications) }
                                            .orEmpty()) +
                                    ("classificationQualifications" to classificationQualifications.entries.filter { it.modelId == entry.id }.map { it.siteMetadata() }) +
                                    ("visionQualifications" to visionQualifications.entries.filter { it.modelId == entry.id }.map { it.siteMetadata() }) +
                                    ("decisionQualifications" to
                                        decisionQualifications?.entries
                                            ?.filter { it.modelId == entry.id }
                                            ?.map { it.siteMetadata(decisionQualifications) }
                                            .orEmpty()) +
                                    ("toolQualifications" to
                                        toolQualifications?.entries
                                            ?.filter { it.modelId == entry.id }
                                            ?.map { it.siteMetadata(toolQualifications) }
                                            .orEmpty()) +
                                    ("speechQualifications" to
                                        speechQualifications?.entries
                                            ?.filter { it.modelId == entry.id }
                                            ?.map { it.siteMetadata(speechQualifications) }
                                            .orEmpty())
                            },
                        ),
                    ) + "\n",
                    StandardCharsets.UTF_8,
                )
                candidateTestPerformanceRegistry.get().asFile.writeText(
                    performanceRegistryProperties(performanceProfiles),
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestPerformanceMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(
                        JsonOutput.toJson(
                            mapOf(
                                "schemaVersion" to 1,
                                "profiles" to
                                    performanceProfiles.map(CatalogPerformanceProfile::raw),
                            ),
                        ),
                    ) + "\n",
                    StandardCharsets.UTF_8,
                )
                candidateTestBenchmarkMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(JsonOutput.toJson(benchmarkDocument)) + "\n",
                    StandardCharsets.UTF_8,
                )
                candidateTestQualificationRegistry.get().asFile.writeText(
                    qualifications.registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestQualificationMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(JsonOutput.toJson(qualifications.raw)) + "\n",
                    StandardCharsets.UTF_8,
                )
                candidateTestToolQualificationRegistry.get().asFile.writeText(
                    toolQualifications?.registryProperties()
                        ?: emptyToolQualificationRegistryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestEmbeddingQualificationRegistry.get().asFile.writeText(
                    embeddingQualifications?.registryProperties()
                        ?: "modeljars.embeddingQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestRerankingQualificationRegistry.get().asFile.writeText(
                    rerankingQualifications?.registryProperties()
                        ?: "modeljars.rerankingQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestClassificationQualificationRegistry.get().asFile.writeText(
                    classificationQualifications.registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestVisionQualificationRegistry.get().asFile.writeText(
                    visionQualifications.registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestDecisionQualificationRegistry.get().asFile.writeText(
                    decisionQualifications?.registryProperties()
                        ?: "modeljars.decisionQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestSpeechQualificationRegistry.get().asFile.writeText(
                    speechQualifications?.registryProperties()
                        ?: emptySpeechQualificationRegistryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                candidateTestComponentQualificationRegistry.get().asFile.writeText(
                    requireNotNull(componentQualifications).registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
            }
        }

    extensions.configure<SourceSetContainer> {
        named("test") {
            resources.srcDir(candidateTestResources)
        }
    }
    tasks.named("processTestResources") {
        dependsOn(generateCandidateTestCatalog)
        dependsOn(candidateTestPayloadTasks)
    }
}

project(":modeljars-cli") {
    description = "Standalone ModelJars catalog and verified model prefetch CLI"
    apply(plugin = "application")
    apply(plugin = "org.graalvm.buildtools.native")

    dependencies {
        implementation(project(":modeljars-core"))
        implementation("info.picocli:picocli:4.7.7")
        implementation("info.picocli:picocli-shell-jline3:4.7.7")
        implementation("com.fasterxml.jackson.core:jackson-databind:$sharedJacksonVersion")
        annotationProcessor("info.picocli:picocli-codegen:4.7.7")
        runtimeOnly(project(":modeljars-catalog"))
        // Generated Spring AI and Spring Boot programs are compiled in-test against the real
        // adapters, so a renamed class or constructor fails the build instead of a user's demo.
        testImplementation(project(":modeljars"))
        testImplementation(project(":modeljars-composite-granite-answerability"))
        testImplementation(project(":modeljars-composite-qwen3-chat-tools")) { isTransitive = false }
        testImplementation("com.integrallis:models-spring-ai:$modelsVersion")
        testImplementation("com.integrallis:models-spring-boot-starter:$modelsVersion")
        testImplementation("org.springframework.ai:spring-ai-client-chat:$springAiVersion")
        testImplementation("org.springframework.ai:spring-ai-rag:$springAiVersion")
        testImplementation("org.springframework.boot:spring-boot-autoconfigure:$springBootVersion")
        // ApplicationContextRunner, for the end-to-end gate that drives a real catalog model
        // through the starter: this is the only test scope where the ModelJars catalog and the
        // Spring starter share a classpath.
        testImplementation("org.springframework.boot:spring-boot-test:$springBootVersion")
        // ApplicationContextRunner's assertions are AssertJ-based, so the runner needs it on the
        // classpath even to compile. Same version models tests use.
        testImplementation("org.assertj:assertj-core:3.27.2")
    }

    tasks.named<Test>("test") {
        // Real-weight gates follow the repo convention: excluded here, run by their own task with
        // the Vector API module added. jdk.incubator.vector is not optional for this runtime, so a
        // test that opens a model cannot run on the default task's JVM.
        exclude("**/*IntegrationIT.class")
    }

    tasks.register<Test>("catalogModelSpringIntegrationTest") {
        description =
            "Drives an installed ModelJar from integrallis.models.catalog-model through the " +
                "Spring starter to a generated answer"
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching("org.modeljars.cli.CatalogModelSpringIntegrationIT")
        }
        jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "4g"
        outputs.upToDateWhen { false }
    }

    val springIntegrationResources = layout.buildDirectory.dir("generated/resources/spring-integration")
    val generateSpringIntegrationVersions =
        tasks.register("generateSpringIntegrationVersions") {
            description = "Records the Models and Spring versions used by generated Spring snippets."
            val output = springIntegrationResources.map {
                it.file("org/modeljars/cli/spring-integration.properties")
            }
            inputs.property("modelsVersion", modelsVersion)
            inputs.property("springAiVersion", springAiVersion)
            inputs.property("springBootVersion", springBootVersion)
            outputs.file(output)
            doLast {
                val file = output.get().asFile
                file.parentFile.mkdirs()
                file.writeText(
                    "modelsVersion=$modelsVersion\n" +
                        "springAiVersion=$springAiVersion\n" +
                        "springBootVersion=$springBootVersion\n",
                    StandardCharsets.ISO_8859_1,
                )
            }
        }
    extensions.configure<SourceSetContainer> {
        named("main") {
            resources.srcDir(springIntegrationResources)
        }
    }
    tasks.named("processResources") {
        dependsOn(generateSpringIntegrationVersions)
    }
    tasks.named<Jar>("sourcesJar") {
        dependsOn(generateSpringIntegrationVersions)
    }
    tasks.withType<Test>().configureEach {
        systemProperty("modeljars.test.jacksonVersion", sharedJacksonVersion)
        systemProperty("modeljars.test.modelsVersion", modelsVersion)
        systemProperty("modeljars.test.springAiVersion", springAiVersion)
        systemProperty("modeljars.test.springBootVersion", springBootVersion)
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    tasks.withType<JavaCompile>().configureEach {
        // Picocli's GraalVM processor observes annotations without claiming them.
        options.compilerArgs.add("-Xlint:-processing")
    }

    tasks.named<org.gradle.language.jvm.tasks.ProcessResources>("processResources") {
        from(rootProject.file("media/banner.txt")) {
            into("org/modeljars/cli")
        }
    }

    extensions.configure<JavaApplication> {
        applicationName = "modeljars"
        mainClass.set("org.modeljars.cli.ModelJarsCli")
        applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
    }

    val graalvmNative = extensions.getByType<GraalVMExtension>()
    (graalvmNative as ExtensionAware).extensions.configure<
        GraalVMReachabilityMetadataRepositoryExtension
    > {
        enabled.set(false)
    }
    graalvmNative.apply {
        binaries.named("main") {
            imageName.set("modeljars")
            mainClass.set("org.modeljars.cli.ModelJarsCli")
            sharedLibrary.set(false)
            buildArgs.add("--no-fallback")
            buildArgs.add("--enable-url-protocols=http,https")
            buildArgs.add("--enable-native-access=ALL-UNNAMED")
        }
        toolchainDetection.set(false)
    }

    tasks.named<Jar>("jar") {
        dependsOn(":modeljars-core:jar", ":modeljars-catalog:jar")
        manifest {
            attributes(
                "Main-Class" to "org.modeljars.cli.ModelJarsCli",
                "Implementation-Version" to project.version.toString(),
            )
        }
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        from({
            configurations.runtimeClasspath.get().map { dependency ->
                if (dependency.isDirectory) dependency else zipTree(dependency)
            }
        })
        exclude(
            "META-INF/*.SF",
            "META-INF/*.DSA",
            "META-INF/*.RSA",
        )
    }
}

project(":modeljars") {
    description = "Application-facing ModelJars JVM Runtime"

    val runtimeQualificationResources =
        layout.buildDirectory.dir("generated/resources/runtime-qualifications")
    val runtimeRagQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/qualifications-v1.properties")
        }
    val runtimeRagQualificationMetadata =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/qualifications-v1.json")
        }
    val runtimeEmbeddingQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/embedding-qualifications-v1.properties")
        }
    val runtimeRerankingQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/reranking-qualifications-v1.properties")
        }
    val runtimeDecisionQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/decision-qualifications-v1.properties")
        }
    val runtimeClassificationQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/classification-qualifications-v2.properties")
        }
    val runtimeVisionQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/vision-qualifications-v1.properties")
        }
    val runtimeToolQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/tool-qualifications-v1.properties")
        }
    val runtimeSpeechQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/speech-qualifications-v1.properties")
        }
    val runtimeComponentQualificationRegistry =
        runtimeQualificationResources.map {
            it.file("META-INF/modeljars/component-qualifications-v1.properties")
        }
    val generateRuntimeQualificationResources =
        tasks.register("generateRuntimeQualificationResources") {
            inputs.file(qualificationCatalogFile)
            if (embeddingQualificationCatalogFile.isFile) {
                inputs.file(embeddingQualificationCatalogFile)
            }
            if (rerankingQualificationCatalogFile.isFile) {
                inputs.file(rerankingQualificationCatalogFile)
            }
            if (decisionQualificationCatalogFile.isFile) {
                inputs.file(decisionQualificationCatalogFile)
                inputs.files(classificationQualificationCatalogFile, rootProject.file("tools/classification-build-metadata.mjs"), rootProject.file("tools/classification-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
            }
            inputs.files(visionQualificationCatalogFile, rootProject.file("tools/vision-build-metadata.mjs"), rootProject.file("tools/vision-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
            if (toolQualificationCatalogFile.isFile) {
                inputs.file(toolQualificationCatalogFile)
            }
            if (speechQualificationCatalogFile.isFile) {
                inputs.file(speechQualificationCatalogFile)
            }
            inputs.file(componentQualificationCatalogFile)
            outputs.files(
                runtimeRagQualificationRegistry,
                runtimeRagQualificationMetadata,
                runtimeEmbeddingQualificationRegistry,
                runtimeRerankingQualificationRegistry,
                runtimeDecisionQualificationRegistry,
                runtimeClassificationQualificationRegistry,
                runtimeVisionQualificationRegistry,
                runtimeToolQualificationRegistry,
                runtimeSpeechQualificationRegistry,
                runtimeComponentQualificationRegistry,
            )
            doLast {
                val qualifications = requireNotNull(ragQualifications)
                val registry = runtimeRagQualificationRegistry.get().asFile
                registry.parentFile.mkdirs()
                registry.writeText(
                    qualifications.registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                runtimeRagQualificationMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(JsonOutput.toJson(qualifications.raw)) + "\n",
                    StandardCharsets.UTF_8,
                )
                runtimeEmbeddingQualificationRegistry.get().asFile.writeText(
                    embeddingQualifications?.registryProperties()
                        ?: "modeljars.embeddingQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                runtimeRerankingQualificationRegistry.get().asFile.writeText(
                    rerankingQualifications?.registryProperties()
                        ?: "modeljars.rerankingQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                runtimeClassificationQualificationRegistry.get().asFile.writeText(
                    classificationQualifications.registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                runtimeVisionQualificationRegistry.get().asFile.writeText(
                    visionQualifications.registryProperties(publicVisionQualifications),
                    StandardCharsets.ISO_8859_1,
                )
                runtimeDecisionQualificationRegistry.get().asFile.writeText(
                    decisionQualifications?.registryProperties()
                        ?: "modeljars.decisionQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                runtimeToolQualificationRegistry.get().asFile.writeText(
                    toolQualifications?.registryProperties()
                        ?: emptyToolQualificationRegistryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                runtimeSpeechQualificationRegistry.get().asFile.writeText(
                    speechQualifications?.registryProperties()
                        ?: emptySpeechQualificationRegistryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                runtimeComponentQualificationRegistry.get().asFile.writeText(
                    requireNotNull(componentQualifications)
                        .registryProperties(qualifiedComponentQualifications),
                    StandardCharsets.ISO_8859_1,
                )
            }
        }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    dependencies {
        api(project(":modeljars-core"))
        api("com.integrallis:models:$modelsVersion")
        api("com.integrallis:backend-java:$modelsVersion")
        api("com.integrallis:backend-native:$modelsVersion")
        api("com.integrallis:models-audio:$modelsVersion")
        api("com.integrallis:models-decisions:$modelsVersion")
        testImplementation(project(":modeljars-catalog"))
        // The Jackson line the Models runtime already resolves; compares tool-call arguments as
        // JSON values in the chat-template round-trip gate.
        testImplementation("com.fasterxml.jackson.core:jackson-databind:$sharedJacksonVersion")
        testImplementation("com.integrallis:models-spring-ai:$modelsVersion")
        testImplementation("org.springframework.ai:spring-ai-client-chat:$springAiVersion")
    }

    extensions.configure<SourceSetContainer> {
        named("main") {
            resources.srcDir(runtimeQualificationResources)
        }
    }
    tasks.named("processResources") {
        dependsOn(generateRuntimeQualificationResources)
    }
    tasks.named<Jar>("sourcesJar") {
        dependsOn(generateRuntimeQualificationResources)
    }

    tasks.register<Test>("routerQualityIntegrationTest") {
        description =
            "Routes between the artifacts cached on this machine, proving the catalog-to-router " +
                "seam: absence stays absence, an unmeasured task scores the declared prior, and a " +
                "quality floor refuses what nobody measured."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter { includeTestsMatching("org.modeljars.RouterQualityEndToEndIntegrationTest") }
        systemProperty("modeljars.integration.router.live", "true")
        jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "4g"
        outputs.upToDateWhen { false }
    }

    tasks.register<Test>("lfm25EmbeddingIntegrationTest") {
        description = "Verifies pinned LFM2.5 weights and CLS embedding through the public ModelJars API."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter { includeTestsMatching("org.modeljars.Lfm25EmbeddingIntegrationTest") }
        systemProperty("modeljars.integration.lfm25.live", "true")
        jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "4g"
        outputs.upToDateWhen { false }
    }

    tasks.register<Test>("embeddingGemma2IntegrationTest") {
        description = "Verifies pinned EmbeddingGemma 2 text weights through the public ModelJars API."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter { includeTestsMatching("org.modeljars.EmbeddingGemma2IntegrationTest") }
        systemProperty("modeljars.integration.embeddinggemma2.live", "true")
        jvmArgs("--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED")
        maxHeapSize = "4g"
        outputs.upToDateWhen { false }
    }

    tasks.register<Test>("qwen25SafetensorsIntegrationTest") {
        description = "Runs the pinned Qwen2.5 Safetensors snapshot through ModelJars."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching("org.modeljars.Qwen25SafetensorsIntegrationTest")
        }
        jvmArgs("--add-modules", "jdk.incubator.vector")
        providers.gradleProperty("qwen25SafetensorsDirectory").orNull?.let {
            systemProperty("modeljars.fixtures.qwen25SafetensorsDirectory", it)
        }
        outputs.upToDateWhen { false }
    }

    tasks.register<Test>("needle2CactIntegrationTest") {
        description = "Runs the pinned Needle 2 CACT artifact through ModelJars tool calling."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching("org.modeljars.Needle2CactIntegrationTest")
        }
        jvmArgs("--add-modules", "jdk.incubator.vector")
        providers.gradleProperty("needle2CactArtifact").orNull?.let {
            systemProperty("modeljars.fixtures.needle2Cact", it)
        }
        outputs.upToDateWhen { false }
    }

    tasks.named<Test>("test") {
        // Real-weight gates run on their own task with the Vector API module added;
        // jdk.incubator.vector is not optional for this runtime, so a test that opens a model
        // cannot run on the default task's JVM. The other modules already exclude this pattern.
        // This module's older gates self-skip on a -D fixture property instead, which is why the
        // exclusion was not needed until a gate found its own artifact through
        // ModelJarsCatalog.locate -- that one has nothing to skip on, and should not.
        exclude("**/*IntegrationIT.class")
    }

    tasks.register<Test>("layaDecisionIntegrationTest") {
        description =
            "Opens the pinned Laya artifact at the path ModelJarsCatalog.locate reports and " +
                "answers one typed question through it"
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter { includeTestsMatching("org.modeljars.LayaDecisionIntegrationIT") }
        jvmArgs("--add-modules", "jdk.incubator.vector")
        outputs.upToDateWhen { false }
    }

    tasks.register<Test>("msMarcoRerankerIntegrationTest") {
        description = "Runs the pinned MS MARCO MiniLM artifact through ModelJars reranking."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching("org.modeljars.MsMarcoRerankerIntegrationTest")
        }
        jvmArgs("--add-modules", "jdk.incubator.vector")
        providers.gradleProperty("msMarcoRerankerArtifact").orNull?.let {
            systemProperty("modeljars.fixtures.msMarcoReranker", it)
        }
        outputs.upToDateWhen { false }
    }

    tasks.register<Test>("mxbaiRerankerIntegrationTest") {
        description = "Runs the pinned mxbai DeBERTa Safetensors artifact through ModelJars."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching("org.modeljars.MxbaiRerankerIntegrationTest")
        }
        jvmArgs("--add-modules", "jdk.incubator.vector")
        providers.gradleProperty("mxbaiRerankerDirectory").orNull?.let {
            systemProperty("modeljars.fixtures.mxbaiRerankerDirectory", it)
        }
        providers.gradleProperty("mxbaiRerankerLive").orNull?.let {
            systemProperty("modeljars.integration.mxbai.live", it)
        }
        outputs.upToDateWhen { false }
        maxHeapSize = "3g"
    }
}

project(":modeljars-composite-qwen3-chat-tools") {
    group = "org.modeljars.composite"
    description = "Experimental Qwen3 chat and tool-selection routing recipe"

    tasks.withType<PublishToMavenRepository>().configureEach {
        onlyIf { qwenChatToolsQualified }
    }

    publishing {
        publications.named<MavenPublication>("maven") {
            artifactId = "qwen3-chat-tools"
        }
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    dependencies {
        api(project(":modeljars"))
        runtimeOnly(
            "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1",
        )
        runtimeOnly(
            "org.modeljars.huggingface:qwen.qwen3-1.7b-gguf.q8_0:3.0.0-q8_0.2",
        )
    }

    tasks.named<Test>("test") {
        exclude("**/*IntegrationIT.class")
    }

    tasks.register<Test>("qualifiedIntegrationTest") {
        description = "Runs the pinned Qwen chat/tools composition through ModelJars."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching(
                "org.modeljars.composite.qwen3.Qwen3ChatToolsIntegrationIT",
            )
        }
        jvmArgs("--add-modules", "jdk.incubator.vector")
        maxHeapSize = "4g"
        outputs.upToDateWhen { false }
    }
}

project(":modeljars-composite-harriet") {
    group = "org.modeljars.composite"
    description = "Harriet: typed, calibrated decisions from a frozen Qwen3.5-4B, in one pass"

    tasks.withType<PublishToMavenRepository>().configureEach {
        onlyIf { harrietQualified }
    }

    publishing {
        publications.named<MavenPublication>("maven") {
            artifactId = "harriet"
        }
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    dependencies {
        api(project(":modeljars"))
        runtimeOnly(
            "org.modeljars.huggingface:unsloth.qwen3.5-4b-gguf.q4_k_m:3.5.0-q4_k_m.2",
        )
    }

    tasks.named<Test>("test") {
        exclude("**/*IntegrationIT.class")
    }
}

project(":modeljars-composite-granite-answerability") {
    group = "org.modeljars.composite"
    description =
        "Granite 4.1 3B base and Integrallis answerability activated-LoRA specialist hybrid recipe"

    tasks.withType<PublishToMavenRepository>().configureEach {
        onlyIf { graniteAnswerabilityQualified }
    }

    publishing {
        publications.named<MavenPublication>("maven") {
            artifactId = "granite-answerability"
        }
    }

    java {
        toolchain {
            languageVersion = JavaLanguageVersion.of(25)
        }
    }

    dependencies {
        api(project(":modeljars"))
        runtimeOnly(
            "org.modeljars.huggingface:ibm-granite.granite-4.1-3b-gguf.q4_k_m:4.1.0-q4_k_m.2",
        )
        runtimeOnly(
            "org.modeljars.github:modeljars.activated-adapters." +
                "granite-4.1-3b-answerability-alora-integrallis.f32:1.0.0-f32.2",
        )
    }

    tasks.named<Test>("test") {
        exclude("**/*IntegrationIT.class")
    }

    tasks.register<Test>("qualifiedIntegrationTest") {
        description =
            "Runs the pinned Granite answerability hybrid through ModelJars on real weights."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        filter {
            includeTestsMatching(
                "org.modeljars.composite.granite.GraniteAnswerabilityIntegrationIT",
            )
        }
        jvmArgs(
            "--add-modules",
            "jdk.incubator.vector",
            "--enable-native-access=ALL-UNNAMED",
        )
        maxHeapSize = "8g"
        outputs.upToDateWhen { false }
    }
}

val graniteAnswerabilityPom =
    project(":modeljars-composite-granite-answerability")
        .layout.buildDirectory.file("publications/maven/pom-default.xml")
val verifyGraniteAnswerabilityPublication =
    tasks.register("verifyGraniteAnswerabilityPublication") {
        dependsOn(
            ":modeljars-composite-granite-answerability:generatePomFileForMavenPublication",
        )
        inputs.file(graniteAnswerabilityPom)

        doLast {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val document =
                factory.newDocumentBuilder().parse(graniteAnswerabilityPom.get().asFile)
            val projectElement = document.documentElement
            fun Element.childText(name: String): String =
                getElementsByTagName(name).item(0)?.textContent
                    ?: error("Composite POM is missing <$name>")
            require(projectElement.childText("groupId") == "org.modeljars.composite") {
                "Granite answerability composite groupId must be org.modeljars.composite"
            }
            require(projectElement.childText("artifactId") == "granite-answerability") {
                "Granite answerability composite artifactId must be granite-answerability"
            }
            require(projectElement.childText("version") == project.version.toString()) {
                "Granite answerability composite version must match the ModelJars release"
            }
            val dependencies = directPomDependencies(document)
            val coordinates =
                (0 until dependencies.length)
                    .map { dependencies.item(it) as Element }
                    .map { dependency ->
                        fun text(name: String): String =
                            dependency.getElementsByTagName(name).item(0)?.textContent
                                ?: error("Composite dependency is missing <$name>")
                        Triple(text("groupId"), text("artifactId"), text("version"))
                    }.toSet()
            require(
                coordinates ==
                    setOf(
                        Triple("org.modeljars", "modeljars", project.version.toString()),
                        Triple(
                            "org.modeljars.huggingface",
                            "ibm-granite.granite-4.1-3b-gguf.q4_k_m",
                            "4.1.0-q4_k_m.2",
                        ),
                        Triple(
                            "org.modeljars.github",
                            "modeljars.activated-adapters." +
                                "granite-4.1-3b-answerability-alora-integrallis.f32",
                            "1.0.0-f32.2",
                        ),
                    ),
            ) {
                "Granite answerability composite must depend on its runtime and exact member markers"
            }
        }
    }

val jvmRuntimePom =
    project(":modeljars").layout.buildDirectory.file("publications/maven/pom-default.xml")
val jvmRuntimePublicationVersion = version.toString()
val verifyJvmRuntimePublication =
    tasks.register("verifyJvmRuntimePublication") {
        dependsOn(":modeljars:generatePomFileForMavenPublication")
        inputs.file(jvmRuntimePom)

        doLast {
            val documentBuilderFactory = DocumentBuilderFactory.newInstance()
            documentBuilderFactory.setFeature(
                "http://apache.org/xml/features/disallow-doctype-decl",
                true,
            )
            val document =
                documentBuilderFactory
                    .newDocumentBuilder()
                    .parse(jvmRuntimePom.get().asFile)

            fun Element.childText(tagName: String): String =
                getElementsByTagName(tagName).item(0)?.textContent
                    ?: error("Missing <$tagName> in JVM Runtime publication POM")

            val projectElement = document.documentElement
            require(projectElement.childText("groupId") == "org.modeljars") {
                "JVM Runtime groupId must be org.modeljars"
            }
            require(projectElement.childText("artifactId") == "modeljars") {
                "JVM Runtime artifactId must be modeljars"
            }
            require(projectElement.childText("version") == jvmRuntimePublicationVersion) {
                "JVM Runtime version must match the project version"
            }

            val dependencies = directPomDependencies(document)
            require(dependencies.length == 6) {
                "JVM Runtime must publish ModelJars Core, Models, Decisions, both execution " +
                    "backends, and audio support"
            }

            fun dependency(artifactId: String): Element =
                (0 until dependencies.length)
                    .map { dependencies.item(it) as Element }
                    .single { it.childText("artifactId") == artifactId }

            val coreDependency = dependency("modeljars-core")
            require(coreDependency.childText("groupId") == "org.modeljars") {
                "JVM Runtime dependency groupId must be org.modeljars"
            }
            require(coreDependency.childText("version") == jvmRuntimePublicationVersion) {
                "JVM Runtime and modeljars-core versions must match"
            }
            require(coreDependency.childText("scope") == "compile") {
                "JVM Runtime must expose modeljars-core in Maven compile scope"
            }

            val modelsDependency = dependency("models")
            require(modelsDependency.childText("groupId") == "com.integrallis") {
                "JVM Runtime must expose the Models library"
            }
            require(modelsDependency.childText("version") == modelsVersion) {
                "JVM Runtime must use the configured Models version"
            }
            require(modelsDependency.childText("scope") == "compile") {
                "JVM Runtime must expose Models in Maven compile scope"
            }

            val decisionsDependency = dependency("models-decisions")
            require(decisionsDependency.childText("groupId") == "com.integrallis") {
                "JVM Runtime decisions support must come from the Models project"
            }
            require(decisionsDependency.childText("version") == modelsVersion) {
                "JVM Runtime decisions support and Models versions must match"
            }
            require(decisionsDependency.childText("scope") == "compile") {
                "JVM Runtime must expose decisions support in Maven compile scope"
            }

            val javaBackendDependency = dependency("backend-java")
            require(javaBackendDependency.childText("groupId") == "com.integrallis") {
                "JVM Runtime Java backend must come from the Models project"
            }
            require(javaBackendDependency.childText("version") == modelsVersion) {
                "JVM Runtime Java backend and Models versions must match"
            }
            require(javaBackendDependency.childText("scope") == "compile") {
                "JVM Runtime must expose the Java backend in Maven compile scope"
            }

            val nativeBackendDependency = dependency("backend-native")
            require(nativeBackendDependency.childText("groupId") == "com.integrallis") {
                "JVM Runtime native backend must come from the Models project"
            }
            require(nativeBackendDependency.childText("version") == modelsVersion) {
                "JVM Runtime native backend and Models versions must match"
            }
            require(nativeBackendDependency.childText("scope") == "compile") {
                "JVM Runtime must expose the native backend in Maven compile scope"
            }

            val audioDependency = dependency("models-audio")
            require(audioDependency.childText("groupId") == "com.integrallis") {
                "JVM Runtime audio support must come from the Models project"
            }
            require(audioDependency.childText("version") == modelsVersion) {
                "JVM Runtime audio support and Models versions must match"
            }
            require(audioDependency.childText("scope") == "compile") {
                "JVM Runtime must expose audio support in Maven compile scope"
            }
        }
    }

val qwenChatToolsPom =
    project(":modeljars-composite-qwen3-chat-tools")
        .layout.buildDirectory.file("publications/maven/pom-default.xml")
val verifyQwenChatToolsPublication =
    tasks.register("verifyQwenChatToolsPublication") {
        dependsOn(
            ":modeljars-composite-qwen3-chat-tools:generatePomFileForMavenPublication",
        )
        inputs.file(qwenChatToolsPom)

        doLast {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val document = factory.newDocumentBuilder().parse(qwenChatToolsPom.get().asFile)
            val projectElement = document.documentElement
            fun Element.childText(name: String): String =
                getElementsByTagName(name).item(0)?.textContent
                    ?: error("Composite POM is missing <$name>")
            require(projectElement.childText("groupId") == "org.modeljars.composite") {
                "Qwen chat/tools composite groupId must be org.modeljars.composite"
            }
            require(projectElement.childText("artifactId") == "qwen3-chat-tools") {
                "Qwen chat/tools composite artifactId must be qwen3-chat-tools"
            }
            require(projectElement.childText("version") == project.version.toString()) {
                "Qwen chat/tools composite version must match the ModelJars release"
            }
            val dependencies = directPomDependencies(document)
            val coordinates =
                (0 until dependencies.length)
                    .map { dependencies.item(it) as Element }
                    .map { dependency ->
                        fun text(name: String): String =
                            dependency.getElementsByTagName(name).item(0)?.textContent
                                ?: error("Composite dependency is missing <$name>")
                        Triple(text("groupId"), text("artifactId"), text("version"))
                    }.toSet()
            require(
                coordinates ==
                    setOf(
                        Triple("org.modeljars", "modeljars", project.version.toString()),
                        Triple(
                            "org.modeljars.huggingface",
                            "ggml-org.qwen3-0.6b-gguf.q4_0",
                            "3.0.0-q4_0.1",
                        ),
                        Triple(
                            "org.modeljars.huggingface",
                            "qwen.qwen3-1.7b-gguf.q8_0",
                            "3.0.0-q8_0.2",
                        ),
                    ),
            ) {
                "Qwen chat/tools composite must depend on its runtime and exact qualified markers"
            }
        }
    }

val publishGitHubPackagesPreview =
    tasks.register("publishGitHubPackagesPreview") {
        group = "publishing"
        description =
            "Publish the JVM Runtime, core, CLI, catalog, and qualified composites for invited testing"
        dependsOn(
            ":modeljars-core:publishMavenPublicationToGitHubPackagesRepository",
            ":modeljars-catalog:publishMavenPublicationToGitHubPackagesRepository",
            ":modeljars-cli:publishMavenPublicationToGitHubPackagesRepository",
            ":modeljars:publishMavenPublicationToGitHubPackagesRepository",
        )
        if (qwenChatToolsQualified) {
            dependsOn(
                ":modeljars-composite-qwen3-chat-tools:" +
                    "publishMavenPublicationToGitHubPackagesRepository",
            )
        }
        if (graniteAnswerabilityQualified) {
            dependsOn(
                ":modeljars-composite-granite-answerability:" +
                    "publishMavenPublicationToGitHubPackagesRepository",
            )
        }
    }

val markerJarTasks = mutableListOf<TaskProvider<Jar>>()
val markerPomTaskNames = mutableListOf<String>()
val markerPomFiles = mutableMapOf<CatalogEntry, Provider<RegularFile>>()

project(":modeljars-catalog") {
    description = "Qualified aggregate catalog and generated ModelJars candidate markers"

    val generatedMarkerReferenceSources =
        layout.buildDirectory.dir("generated/sources/marker-references/java/main")
    val generateMarkerReferenceSources =
        tasks.register("generateMarkerReferenceSources") {
            inputs.file(rootProject.file("catalog/models.json"))
            outputs.dir(generatedMarkerReferenceSources)

            doLast {
                val sourceRoot = generatedMarkerReferenceSources.get().asFile
                project.delete(sourceRoot)
                catalogEntries.forEach { entry ->
                    val className = markerReferenceClassName(entry.id)
                    require(className.matches(Regex("[A-Z][A-Za-z0-9_]*"))) {
                        "Catalog ID cannot become a Java class name: ${entry.id}"
                    }
                    val source =
                        sourceRoot.resolve("org/modeljars/catalog/$className.java")
                    source.parentFile.mkdirs()
                    source.writeText(
                        "package org.modeljars.catalog;\n\n" +
                            "import org.modeljars.ModelJar;\n\n" +
                            "/** Type-safe reference carried by the ${entry.id} marker JAR. */\n" +
                            "public final class $className {\n" +
                            "  /** Exact marker coordinate for this model artifact. */\n" +
                            "  public static final ModelJar MODEL =\n" +
                            "      ModelJar.of(\"${entry.markerCoordinate}\");\n\n" +
                            "  private $className() {}\n" +
                            "}\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }
        }

    val generatedCatalogResources =
        layout.buildDirectory.dir("generated/catalog-resources/main")
    val publicClasspathPayloads =
        publicCatalogEntries.filter { it.packaging == "classpath" }
    val publicPayloadFingerprint =
        sha256(
            publicClasspathPayloads
                .joinToString("\n") { "${it.id}:${it.sha256}" }
                .toByteArray(StandardCharsets.UTF_8),
        )
    val generatedPayloadResources =
        layout.buildDirectory.dir(
            "generated/catalog-payloads/$publicPayloadFingerprint/main",
        )
    val bundledPayloadTasks =
        publicClasspathPayloads
            .associateWith { entry ->
                val resource = requireNotNull(entry.classpathResource)
                val payload = generatedPayloadResources.map { it.file(resource) }
                tasks.register("preparePayload${taskSuffix(entry.id)}") {
                    inputs.property("downloadUri", entry.downloadUri)
                    inputs.property("sha256", entry.sha256)
                    inputs.property("sizeBytes", entry.sizeBytes)
                    outputs.file(payload)
                    doLast {
                        downloadPayload(entry, payload.get().asFile.toPath())
                    }
                }
            }
    val aggregateRegistry =
        generatedCatalogResources.map { it.file("META-INF/modeljars/registry.properties") }
    val aggregateMetadata =
        generatedCatalogResources.map { it.file("META-INF/modeljars/catalog.json") }
    val aggregatePerformanceRegistry =
        generatedCatalogResources.map { it.file("META-INF/modeljars/performance-v1.properties") }
    val aggregatePerformanceMetadata =
        generatedCatalogResources.map { it.file("META-INF/modeljars/performance-v1.json") }
    val aggregateBenchmarkMetadata =
        generatedCatalogResources.map { it.file("META-INF/modeljars/benchmarks-v2.json") }
    val aggregateQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/qualifications-v1.properties")
        }
    val aggregateQualificationMetadata =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/qualifications-v1.json")
        }
    val aggregateEmbeddingQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/embedding-qualifications-v1.properties")
        }
    val aggregateRerankingQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/reranking-qualifications-v1.properties")
        }
    val aggregateDecisionQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/decision-qualifications-v1.properties")
        }
    val aggregateClassificationQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/classification-qualifications-v2.properties")
        }
    val aggregateVisionQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/vision-qualifications-v1.properties")
        }
    val aggregateToolQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/tool-qualifications-v1.properties")
        }
    val aggregateSpeechQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/speech-qualifications-v1.properties")
        }
    val aggregateComponentQualificationRegistry =
        generatedCatalogResources.map {
            it.file("META-INF/modeljars/component-qualifications-v1.properties")
        }
    val generateCatalogResources =
        tasks.register("generateCatalogResources") {
            inputs.file(rootProject.file("catalog/models.json"))
            inputs.file(rootProject.file("catalog/compositions.json"))
            inputs.file(rootProject.file("catalog/performance-profiles.json"))
            inputs.file(rootProject.file("catalog/benchmarks.json"))
            inputs.file(rootProject.file("catalog/model-profiles.json"))
            inputs.file(rootProject.file("catalog/generation-safety.json"))
            if (qualificationCatalogFile.isFile) {
                inputs.file(qualificationCatalogFile)
            }
            if (embeddingQualificationCatalogFile.isFile) {
                inputs.file(embeddingQualificationCatalogFile)
            }
            if (rerankingQualificationCatalogFile.isFile) {
                inputs.file(rerankingQualificationCatalogFile)
            }
            if (decisionQualificationCatalogFile.isFile) {
                inputs.file(decisionQualificationCatalogFile)
                inputs.files(classificationQualificationCatalogFile, rootProject.file("tools/classification-build-metadata.mjs"), rootProject.file("tools/classification-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
            }
            inputs.files(visionQualificationCatalogFile, rootProject.file("tools/vision-build-metadata.mjs"), rootProject.file("tools/vision-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
            if (toolQualificationCatalogFile.isFile) {
                inputs.file(toolQualificationCatalogFile)
            }
            if (speechQualificationCatalogFile.isFile) {
                inputs.file(speechQualificationCatalogFile)
            }
            if (componentQualificationCatalogFile.isFile) {
                inputs.file(componentQualificationCatalogFile)
            }
            outputs.files(
                aggregateRegistry,
                aggregateMetadata,
                aggregatePerformanceRegistry,
                aggregatePerformanceMetadata,
                aggregateBenchmarkMetadata,
                aggregateQualificationRegistry,
                aggregateQualificationMetadata,
                aggregateEmbeddingQualificationRegistry,
                aggregateRerankingQualificationRegistry,
                aggregateDecisionQualificationRegistry,
                aggregateClassificationQualificationRegistry,
                aggregateVisionQualificationRegistry,
                aggregateToolQualificationRegistry,
                aggregateSpeechQualificationRegistry,
                aggregateComponentQualificationRegistry,
            )
            doLast {
                val registry = aggregateRegistry.get().asFile
                registry.parentFile.mkdirs()
                registry.writeText(
                    runtimeCatalogEntries.joinToString("\n") { it.registryProperties().trimEnd() } +
                        "\n" +
                        catalogCompositions.joinToString("\n") {
                            it.registryProperties().trimEnd()
                        } +
                        "\n" +
                        "modeljars.modelProfiles.schemaVersion=1\n" +
                        runtimeCatalogEntries
                            .mapNotNull { entry ->
                                catalogModelProfiles[entry.id]?.let {
                                    catalogModelProfileProperties(
                                        entry.id,
                                        it,
                                        catalogRepetitionLoops[entry.id].orEmpty(),
                                    )
                                }
                            }
                            .joinToString(""),
                    StandardCharsets.ISO_8859_1,
                )
                aggregateMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(
                        JsonOutput.toJson(
                            runtimeCatalogEntries.map { entry ->
                                entry.raw +
                                    (catalogModelProfiles[entry.id]
                                        ?.let { mapOf("modelProfile" to it) }
                                        ?: emptyMap()) +
                                    (catalogRepetitionLoops[entry.id]
                                        ?.let { mapOf("repetitionLoopMeasurements" to it) }
                                        ?: emptyMap()) +
                                    ("performanceProfiles" to
                                        publicPerformanceProfiles
                                            .filter { it.modelId == entry.id }
                                            .map(CatalogPerformanceProfile::raw)) +
                                    ("ragQualifications" to
                                        publicQualifications
                                            .filter { it.modelId == entry.id }
                                            .map {
                                                it.siteMetadata(requireNotNull(ragQualifications))
                                            }) +
                                    ("embeddingQualifications" to
                                        publicEmbeddingQualifications
                                            .filter { it.modelId == entry.id }
                                            .map {
                                                it.siteMetadata(
                                                    requireNotNull(embeddingQualifications),
                                                )
                                            }) +
                                    ("rerankingQualifications" to
                                        publicRerankingQualifications
                                            .filter { it.modelId == entry.id }
                                            .map {
                                                it.siteMetadata(
                                                    requireNotNull(rerankingQualifications),
                                                )
                                            }) +
                                    ("classificationQualifications" to classificationQualifications.entries.filter { it.modelId == entry.id }.map { it.siteMetadata() }) +
                                    ("visionQualifications" to visionQualifications.entries.filter { it.modelId == entry.id }.map { it.siteMetadata() }) +
                                    ("decisionQualifications" to
                                        publicDecisionQualifications
                                            .filter { it.modelId == entry.id }
                                            .map {
                                                it.siteMetadata(
                                                    requireNotNull(decisionQualifications),
                                                )
                                            }) +
                                    ("toolQualifications" to
                                        publicToolQualifications
                                            .filter { it.modelId == entry.id }
                                            .map {
                                                it.siteMetadata(requireNotNull(toolQualifications))
                                            }) +
                                    ("speechQualifications" to
                                        publicSpeechQualifications
                                            .filter { it.modelId == entry.id }
                                            .map {
                                                it.siteMetadata(requireNotNull(speechQualifications))
                                            }) +
                                    if (entry.id in qualifiedComponentIds) {
                                        mapOf(
                                            "componentQualifications" to
                                                qualifiedComponentQualifications
                                                    .filter { it.modelId == entry.id }
                                                    .map { it.raw },
                                        )
                                    } else {
                                        emptyMap()
                                    }
                            } + catalogCompositions.map { it.raw },
                        ),
                    ) +
                        "\n",
                    StandardCharsets.UTF_8,
                )
                aggregateEmbeddingQualificationRegistry.get().asFile.writeText(
                    embeddingQualifications
                        ?.registryProperties(publicEmbeddingQualifications)
                        ?: "modeljars.embeddingQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                aggregateRerankingQualificationRegistry.get().asFile.writeText(
                    rerankingQualifications
                        ?.registryProperties(publicRerankingQualifications)
                        ?: "modeljars.rerankingQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                aggregateClassificationQualificationRegistry.get().asFile.writeText(
                    classificationQualifications.registryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                aggregateVisionQualificationRegistry.get().asFile.writeText(
                    visionQualifications.registryProperties(publicVisionQualifications),
                    StandardCharsets.ISO_8859_1,
                )
                aggregateDecisionQualificationRegistry.get().asFile.writeText(
                    decisionQualifications
                        ?.registryProperties(publicDecisionQualifications)
                        ?: "modeljars.decisionQualifications.schemaVersion=1\n",
                    StandardCharsets.ISO_8859_1,
                )
                aggregateToolQualificationRegistry.get().asFile.writeText(
                    toolQualifications?.registryProperties(publicToolQualifications)
                        ?: emptyToolQualificationRegistryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                aggregateSpeechQualificationRegistry.get().asFile.writeText(
                    speechQualifications?.registryProperties(publicSpeechQualifications)
                        ?: emptySpeechQualificationRegistryProperties(),
                    StandardCharsets.ISO_8859_1,
                )
                aggregateComponentQualificationRegistry.get().asFile.writeText(
                    requireNotNull(componentQualifications)
                        .registryProperties(qualifiedComponentQualifications),
                    StandardCharsets.ISO_8859_1,
                )
                aggregatePerformanceRegistry.get().asFile.writeText(
                    performanceRegistryProperties(publicPerformanceProfiles),
                    StandardCharsets.ISO_8859_1,
                )
                aggregatePerformanceMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(
                        JsonOutput.toJson(
                            mapOf(
                                "schemaVersion" to 1,
                                "profiles" to
                                    publicPerformanceProfiles.map(CatalogPerformanceProfile::raw),
                            ),
                        ),
                    ) + "\n",
                    StandardCharsets.UTF_8,
                )
                aggregateBenchmarkMetadata.get().asFile.writeText(
                    JsonOutput.prettyPrint(JsonOutput.toJson(publicBenchmarkDocument)) + "\n",
                    StandardCharsets.UTF_8,
                )
                val qualificationRegistry = aggregateQualificationRegistry.get().asFile
                val qualificationMetadata = aggregateQualificationMetadata.get().asFile
                if (ragQualifications == null) {
                    qualificationRegistry.delete()
                    qualificationMetadata.delete()
                } else {
                    qualificationRegistry.writeText(
                        ragQualifications.registryProperties(publicQualifications),
                        StandardCharsets.ISO_8859_1,
                    )
                    qualificationMetadata.writeText(
                        JsonOutput.prettyPrint(
                            JsonOutput.toJson(publicQualificationDocument),
                        ) + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }
        }

    extensions.configure<SourceSetContainer> {
        named("main") {
            java.srcDir(generatedMarkerReferenceSources)
            resources.srcDir(generatedCatalogResources)
            resources.srcDir(generatedPayloadResources)
        }
    }
    tasks.named("compileJava") {
        dependsOn(generateMarkerReferenceSources)
    }
    tasks.named("processResources") {
        dependsOn(generateCatalogResources)
        dependsOn(bundledPayloadTasks.values)
    }
    tasks.named<Jar>("sourcesJar") {
        dependsOn(generateMarkerReferenceSources)
        dependsOn(generateCatalogResources)
        dependsOn(bundledPayloadTasks.values)
        catalogEntries
            .filter { it.id !in publicModelIds }
            .forEach { entry ->
                exclude(
                    "org/modeljars/catalog/${markerReferenceClassName(entry.id)}.java",
                )
            }
    }
    tasks.named<Jar>("jar") {
        catalogEntries
            .filter { it.id !in publicModelIds }
            .forEach { entry ->
                exclude(
                    "org/modeljars/catalog/${markerReferenceClassName(entry.id)}.class",
                )
            }
    }
    tasks.named<Javadoc>("javadoc") {
        dependsOn(generateMarkerReferenceSources)
        setSource(
            publicCatalogEntries.map { entry ->
                generatedMarkerReferenceSources.map {
                    it.file(
                        "org/modeljars/catalog/" +
                            "${markerReferenceClassName(entry.id)}.java",
                    )
                }
            },
        )
    }

    dependencies {
        api(project(":modeljars-core"))
    }

    val mainSourceSet = extensions.getByType<SourceSetContainer>().named("main")

    catalogEntries.forEach { entry ->
        val suffix = taskSuffix(entry.id)
        val markerRoot = layout.buildDirectory.dir("generated/markers/${entry.id}/main")
        val markerPayloadTask =
            entry.classpathResource?.let { resource ->
                val payload = markerRoot.map { it.file(resource) }
                tasks.register("prepareMarkerPayload$suffix") {
                    inputs.property("downloadUri", entry.downloadUri)
                    inputs.property("sha256", entry.sha256)
                    inputs.property("sizeBytes", entry.sizeBytes)
                    outputs.file(payload)
                    doLast {
                        downloadPayload(entry, payload.get().asFile.toPath())
                    }
                }
            }
        val markerRegistry = markerRoot.map { it.file("META-INF/modeljars/registry.properties") }
        val markerMetadata = markerRoot.map { it.file("META-INF/modeljars/model.json") }
        val markerPerformanceRegistry =
            markerRoot.map { it.file("META-INF/modeljars/performance-v1.properties") }
        val markerPerformanceMetadata =
            markerRoot.map { it.file("META-INF/modeljars/performance-v1.json") }
        val markerQualificationRegistry =
            markerRoot.map { it.file("META-INF/modeljars/qualifications-v1.properties") }
        val markerQualificationMetadata =
            markerRoot.map { it.file("META-INF/modeljars/qualifications-v1.json") }
        val markerEmbeddingQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/embedding-qualifications-v1.properties")
            }
        val markerRerankingQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/reranking-qualifications-v1.properties")
            }
        val markerDecisionQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/decision-qualifications-v1.properties")
            }
    val markerClassificationQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/classification-qualifications-v2.properties")
            }
        val markerVisionQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/vision-qualifications-v1.properties")
            }
        val markerToolQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/tool-qualifications-v1.properties")
            }
        val markerSpeechQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/speech-qualifications-v1.properties")
            }
        val markerComponentQualificationMetadata =
            markerRoot.map {
                it.file("META-INF/modeljars/component-qualifications-v1.json")
            }
        val markerComponentQualificationRegistry =
            markerRoot.map {
                it.file("META-INF/modeljars/component-qualifications-v1.properties")
            }
        val markerDocs = markerRoot.map { it.file("META-INF/modeljars/README.txt") }
        val generateMarker =
            tasks.register("generateMarker$suffix") {
                inputs.file(rootProject.file("catalog/models.json"))
                inputs.file(rootProject.file("catalog/performance-profiles.json"))
                inputs.file(qualificationCatalogFile)
                if (embeddingQualificationCatalogFile.isFile) {
                    inputs.file(embeddingQualificationCatalogFile)
                }
                if (toolQualificationCatalogFile.isFile) {
                    inputs.file(toolQualificationCatalogFile)
                }
                if (rerankingQualificationCatalogFile.isFile) {
                    inputs.file(rerankingQualificationCatalogFile)
                }
                if (decisionQualificationCatalogFile.isFile) {
                    inputs.file(decisionQualificationCatalogFile)
                inputs.files(classificationQualificationCatalogFile, rootProject.file("tools/classification-build-metadata.mjs"), rootProject.file("tools/classification-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
                }
                inputs.files(visionQualificationCatalogFile, rootProject.file("tools/vision-build-metadata.mjs"), rootProject.file("tools/vision-qualifications.mjs"), rootProject.file("tools/model-publications.mjs"))
                if (speechQualificationCatalogFile.isFile) {
                    inputs.file(speechQualificationCatalogFile)
                }
                if (componentQualificationCatalogFile.isFile) {
                    inputs.file(componentQualificationCatalogFile)
                }
                outputs.files(
                    markerRegistry,
                    markerMetadata,
                    markerPerformanceRegistry,
                    markerPerformanceMetadata,
                    markerQualificationRegistry,
                    markerQualificationMetadata,
                    markerEmbeddingQualificationRegistry,
                    markerRerankingQualificationRegistry,
                    markerDecisionQualificationRegistry,
                markerClassificationQualificationRegistry,
                markerVisionQualificationRegistry,
                    markerToolQualificationRegistry,
                    markerSpeechQualificationRegistry,
                    markerComponentQualificationRegistry,
                    markerComponentQualificationMetadata,
                    markerDocs,
                )
                doLast {
                    val modelProfiles = performanceProfiles.filter { it.modelId == entry.id }
                    val modelQualifications =
                        requireNotNull(ragQualifications).entries.filter {
                            it.modelId == entry.id
                        }
                    val modelToolQualifications =
                        toolQualifications?.entries?.filter { it.modelId == entry.id }.orEmpty()
                    val modelRerankingQualifications =
                        rerankingQualifications?.entries?.filter { it.modelId == entry.id }.orEmpty()
                    val modelDecisionQualifications =
                        decisionQualifications?.entries?.filter { it.modelId == entry.id }.orEmpty()
                    val modelSpeechQualifications =
                        speechQualifications?.entries?.filter { it.modelId == entry.id }.orEmpty()
                    val modelComponentQualifications =
                        componentQualifications
                            ?.entries
                            ?.filter { it.modelId == entry.id }
                            .orEmpty()
                    val registry = markerRegistry.get().asFile
                    registry.parentFile.mkdirs()
                    registry.writeText(entry.registryProperties(), StandardCharsets.ISO_8859_1)
                    markerMetadata.get().asFile.writeText(
                        JsonOutput.prettyPrint(
                            JsonOutput.toJson(
                                entry.raw +
                                    ("ragQualifications" to
                                        modelQualifications.map {
                                            it.siteMetadata(requireNotNull(ragQualifications))
                                        }) +
                                    ("rerankingQualifications" to
                                        modelRerankingQualifications.map {
                                            it.siteMetadata(requireNotNull(rerankingQualifications))
                                        }) +
                                    ("classificationQualifications" to classificationQualifications.entries.filter { it.modelId == entry.id }.map { it.siteMetadata() }) +
                                    ("visionQualifications" to visionQualifications.entries.filter { it.modelId == entry.id }.map { it.siteMetadata() }) +
                                    ("decisionQualifications" to
                                        modelDecisionQualifications.map {
                                            it.siteMetadata(requireNotNull(decisionQualifications))
                                        }) +
                                    ("toolQualifications" to
                                        modelToolQualifications.map {
                                            it.siteMetadata(requireNotNull(toolQualifications))
                                        }) +
                                    ("speechQualifications" to
                                        modelSpeechQualifications.map {
                                            it.siteMetadata(requireNotNull(speechQualifications))
                                        }) +
                                    if (modelComponentQualifications.isEmpty()) {
                                        emptyMap()
                                    } else {
                                        mapOf(
                                            "componentQualifications" to
                                                modelComponentQualifications.map { it.raw },
                                        )
                                    },
                            ),
                        ) + "\n",
                        StandardCharsets.UTF_8,
                    )
                    markerPerformanceRegistry.get().asFile.writeText(
                        performanceRegistryProperties(modelProfiles),
                        StandardCharsets.ISO_8859_1,
                    )
                    markerPerformanceMetadata.get().asFile.writeText(
                        JsonOutput.prettyPrint(
                            JsonOutput.toJson(
                                mapOf(
                                    "schemaVersion" to 1,
                                    "profiles" to modelProfiles.map(CatalogPerformanceProfile::raw),
                                ),
                            ),
                        ) + "\n",
                        StandardCharsets.UTF_8,
                    )
                    markerQualificationRegistry.get().asFile.writeText(
                        requireNotNull(ragQualifications)
                            .registryProperties(modelQualifications),
                        StandardCharsets.ISO_8859_1,
                    )
                    markerQualificationMetadata.get().asFile.writeText(
                        JsonOutput.prettyPrint(
                            JsonOutput.toJson(
                                requireNotNull(ragQualifications).raw +
                                    mapOf(
                                        "entries" to
                                            modelQualifications.map(
                                                CatalogRagQualification::raw,
                                            ),
                                        "qualifiedModels" to
                                            modelQualifications.count(
                                                CatalogRagQualification::qualified,
                                            ),
                                        "rejectedModels" to
                                            modelQualifications.count { !it.qualified },
                                    ),
                            ),
                        ) + "\n",
                        StandardCharsets.UTF_8,
                    )
                    markerEmbeddingQualificationRegistry.get().asFile.writeText(
                        embeddingQualifications?.registryProperties(
                            embeddingQualifications.entries.filter { it.modelId == entry.id },
                        ) ?: "modeljars.embeddingQualifications.schemaVersion=1\n",
                        StandardCharsets.ISO_8859_1,
                    )
                    markerRerankingQualificationRegistry.get().asFile.writeText(
                        rerankingQualifications?.registryProperties(modelRerankingQualifications)
                            ?: "modeljars.rerankingQualifications.schemaVersion=1\n",
                        StandardCharsets.ISO_8859_1,
                    )
                    markerClassificationQualificationRegistry.get().asFile.writeText(
                        classificationQualifications.registryProperties(classificationQualifications.entries.filter { it.modelId == entry.id }),
                        StandardCharsets.ISO_8859_1,
                    )
                    markerVisionQualificationRegistry.get().asFile.writeText(
                        visionQualifications.registryProperties(visionQualifications.entries.filter { it.modelId == entry.id }),
                        StandardCharsets.ISO_8859_1,
                    )
                    markerDecisionQualificationRegistry.get().asFile.writeText(
                        decisionQualifications?.registryProperties(modelDecisionQualifications)
                            ?: "modeljars.decisionQualifications.schemaVersion=1\n",
                        StandardCharsets.ISO_8859_1,
                    )
                    markerToolQualificationRegistry.get().asFile.writeText(
                        toolQualifications?.registryProperties(modelToolQualifications)
                            ?: emptyToolQualificationRegistryProperties(),
                        StandardCharsets.ISO_8859_1,
                    )
                    markerSpeechQualificationRegistry.get().asFile.writeText(
                        speechQualifications?.registryProperties(modelSpeechQualifications)
                            ?: emptySpeechQualificationRegistryProperties(),
                        StandardCharsets.ISO_8859_1,
                    )
                    markerComponentQualificationRegistry.get().asFile.writeText(
                        requireNotNull(componentQualifications)
                            .registryProperties(modelComponentQualifications),
                        StandardCharsets.ISO_8859_1,
                    )
                    val componentMetadata = markerComponentQualificationMetadata.get().asFile
                    if (modelComponentQualifications.isEmpty()) {
                        componentMetadata.delete()
                    } else {
                        componentMetadata.writeText(
                            JsonOutput.prettyPrint(
                                JsonOutput.toJson(
                                    requireNotNull(componentQualifications).raw +
                                        mapOf(
                                            "entries" to
                                                modelComponentQualifications.map { it.raw },
                                            "qualifiedModels" to
                                                modelComponentQualifications.count { it.qualified },
                                            "rejectedModels" to
                                                modelComponentQualifications.count { !it.qualified },
                                        ),
                                ),
                            ) + "\n",
                            StandardCharsets.UTF_8,
                        )
                    }
                    markerDocs.get().asFile.writeText(
                        "Generated ModelJars metadata for ${entry.markerCoordinate}\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }

        val markerJar =
            tasks.register<Jar>("markerJar$suffix") {
                dependsOn(generateMarker)
                dependsOn(tasks.named("compileJava"))
                markerPayloadTask?.let { payloadTask ->
                    dependsOn(payloadTask)
                    from(markerRoot) {
                        include(requireNotNull(entry.classpathResource))
                    }
                }
                archiveBaseName.set(entry.artifactId)
                archiveVersion.set(entry.markerVersion)
                destinationDirectory.set(layout.buildDirectory.dir("libs/markers"))
                from(markerRoot) {
                    include(
                        "META-INF/modeljars/registry.properties",
                        "META-INF/modeljars/model.json",
                        "META-INF/modeljars/performance-v1.properties",
                        "META-INF/modeljars/performance-v1.json",
                        "META-INF/modeljars/qualifications-v1.properties",
                        "META-INF/modeljars/embedding-qualifications-v1.properties",
                        "META-INF/modeljars/reranking-qualifications-v1.properties",
                        "META-INF/modeljars/decision-qualifications-v1.properties",
                        "META-INF/modeljars/classification-qualifications-v2.properties",
                        "META-INF/modeljars/vision-qualifications-v1.properties",
                        "META-INF/modeljars/tool-qualifications-v1.properties",
                        "META-INF/modeljars/speech-qualifications-v1.properties",
                        "META-INF/modeljars/component-qualifications-v1.properties",
                        "META-INF/modeljars/component-qualifications-v1.json",
                        "META-INF/modeljars/qualifications-v1.json",
                    )
                }
                from(mainSourceSet.map { it.output.classesDirs }) {
                    include(
                        "org/modeljars/catalog/${markerReferenceClassName(entry.id)}.class",
                    )
                }
            }
        val markerSourcesJar =
            tasks.register<Jar>("markerSourcesJar$suffix") {
                dependsOn(generateMarker)
                dependsOn(generateMarkerReferenceSources)
                archiveBaseName.set(entry.artifactId)
                archiveVersion.set(entry.markerVersion)
                archiveClassifier.set("sources")
                destinationDirectory.set(layout.buildDirectory.dir("libs/markers"))
                from(markerRoot) {
                    include("META-INF/modeljars/model.json")
                    include("META-INF/modeljars/performance-v1.json")
                    include("META-INF/modeljars/qualifications-v1.json")
                    include("META-INF/modeljars/component-qualifications-v1.json")
                }
                from(generatedMarkerReferenceSources) {
                    include(
                        "org/modeljars/catalog/${markerReferenceClassName(entry.id)}.java",
                    )
                }
            }
        val markerJavadocJar =
            tasks.register<Jar>("markerJavadocJar$suffix") {
                dependsOn(generateMarker)
                archiveBaseName.set(entry.artifactId)
                archiveVersion.set(entry.markerVersion)
                archiveClassifier.set("javadoc")
                destinationDirectory.set(layout.buildDirectory.dir("libs/markers"))
                from(markerRoot) {
                    include("META-INF/modeljars/README.txt")
                }
            }

        markerJarTasks.add(markerJar)
        tasks.named("assemble") {
            dependsOn(markerJar)
        }

        publishing {
            publications {
                create<MavenPublication>("marker$suffix") {
                    groupId = entry.groupId
                    artifactId = entry.artifactId
                    version = entry.markerVersion
                    artifact(markerJar)
                    artifact(markerSourcesJar)
                    artifact(markerJavadocJar)
                    pom {
                        name.set(entry.name)
                        description.set(entry.description)
                        url.set(entry.sourceUri)
                        licenses {
                            license {
                                name.set(entry.license)
                                url.set(entry.licenseUri ?: entry.sourceUri)
                            }
                        }
                        developers {
                            developer {
                                id.set("modeljars-maintainers")
                                name.set("ModelJars maintainers")
                                organization.set("ModelJars")
                                organizationUrl.set("https://modeljars.org")
                            }
                        }
                        scm {
                            connection.set("scm:git:https://github.com/ModelJars/modeljars.git")
                            developerConnection.set(
                                "scm:git:ssh://git@github.com/ModelJars/modeljars.git",
                            )
                            url.set("https://github.com/ModelJars/modeljars")
                        }
                    }
                }
            }
        }
        markerPomTaskNames.add(
            ":modeljars-catalog:generatePomFileForMarker${suffix}Publication",
        )
        markerPomFiles[entry] =
            layout.buildDirectory.file("publications/marker$suffix/pom-default.xml")
    }
}

val verifyMarkerPublicationIndependence =
    tasks.register("verifyMarkerPublicationIndependence") {
        group = "verification"
        description = "Verify each model marker publication has no runtime dependencies"
        dependsOn(markerPomTaskNames)
        inputs.files(markerPomFiles.values)

        doLast {
            val documentBuilderFactory = DocumentBuilderFactory.newInstance()
            documentBuilderFactory.setFeature(
                "http://apache.org/xml/features/disallow-doctype-decl",
                true,
            )
            markerPomFiles.forEach { (entry, pomFile) ->
                val pom = pomFile.get().asFile
                require(pom.isFile) { "Marker POM was not generated: $pom" }
                val document = documentBuilderFactory.newDocumentBuilder().parse(pom)
                require(document.getElementsByTagName("dependency").length == 0) {
                    "Model marker ${entry.markerCoordinate} must not depend on Models or any runtime"
                }
            }
        }
    }

val aggregateCatalogJar =
    project(":modeljars-catalog").tasks.named<Jar>("jar").flatMap { it.archiveFile }
val generatedSiteCatalog = layout.buildDirectory.file("generated/site/catalog.json")
val generatedCliCatalog = layout.buildDirectory.file("generated/site/registry.properties")
val generatedCliCatalogHash =
    layout.buildDirectory.file("generated/site/registry.properties.sha256")
val generatedSiteBenchmarks = layout.buildDirectory.file("generated/site/benchmarks.json")
val generatedSiteQualifications =
    layout.buildDirectory.file("generated/site/qualifications.json")
val generateSiteCatalog =
    tasks.register("generateSiteCatalog") {
        dependsOn(aggregateCatalogJar)
        inputs.file(aggregateCatalogJar)
        inputs.file(file("catalog/compositions.json"))
        outputs.files(
            generatedSiteCatalog,
            generatedCliCatalog,
            generatedCliCatalogHash,
            generatedSiteBenchmarks,
            generatedSiteQualifications,
        )
        doLast {
            val catalogOutput = generatedSiteCatalog.get().asFile
            val cliCatalogOutput = generatedCliCatalog.get().asFile
            val cliCatalogHashOutput = generatedCliCatalogHash.get().asFile
            val benchmarkOutput = generatedSiteBenchmarks.get().asFile
            val qualificationOutput = generatedSiteQualifications.get().asFile
            catalogOutput.parentFile.mkdirs()
            ZipFile(aggregateCatalogJar.get().asFile).use { zip ->
                val registry =
                    zip.getEntry("META-INF/modeljars/registry.properties")
                        ?: error("Aggregate ModelJars registry is missing")
                val registryBytes = zip.getInputStream(registry).use { it.readAllBytes() }
                cliCatalogOutput.writeBytes(registryBytes)
                cliCatalogHashOutput.writeText(
                    sha256(registryBytes) + "\n",
                    StandardCharsets.US_ASCII,
                )
                val catalogMetadata =
                    zip.getEntry("META-INF/modeljars/catalog.json")
                        ?: error("Aggregate ModelJars catalog metadata is missing")
                zip.getInputStream(catalogMetadata).use { input ->
                    val models =
                        (JsonSlurper().parse(input) as? List<*>)
                            ?: error("Aggregate ModelJars catalog metadata must be an array")
                    val publicModels =
                        models.filter { model ->
                            model.stringKeyMap("Aggregate site model").requiredString("id") in
                                publicModelIds
                        }
                    val publicEntries = publicModels + catalogCompositions.map { it.raw }
                    catalogOutput.writeText(
                        JsonOutput.prettyPrint(JsonOutput.toJson(publicEntries)) + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
                val benchmarkMetadata =
                    zip.getEntry("META-INF/modeljars/benchmarks-v2.json")
                        ?: error("Aggregate ModelJars benchmark metadata is missing")
                zip.getInputStream(benchmarkMetadata).use { input ->
                    val benchmarks =
                        JsonSlurper()
                            .parse(input)
                            .stringKeyMap("Aggregate ModelJars benchmark metadata")
                    val publicComparisons =
                        ((benchmarks["inferenceComparisons"] as? List<*>)
                                ?: error("Aggregate benchmark metadata must contain comparisons"))
                            .filter { comparison ->
                                comparison
                                    .stringKeyMap("Aggregate inference comparison")
                                    .requiredString("modelId") in publicModelIds
                            }
                    benchmarkOutput.writeText(
                        JsonOutput.prettyPrint(
                            JsonOutput.toJson(
                                benchmarks + ("inferenceComparisons" to publicComparisons),
                            ),
                        ) + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
                val qualificationMetadata =
                    zip.getEntry("META-INF/modeljars/qualifications-v1.json")
                    ?: error("Aggregate ModelJars qualification metadata is missing")
                zip.getInputStream(qualificationMetadata).use { input ->
                    val qualifications =
                        JsonSlurper()
                            .parse(input)
                            .stringKeyMap("Aggregate ModelJars qualification metadata")
                    val entries =
                        ((qualifications["entries"] as? List<*>)
                                ?: error("Aggregate qualification metadata must contain entries"))
                            .filter { entry ->
                                val values =
                                    entry.stringKeyMap("Aggregate qualification entry")
                                values["qualified"] == true &&
                                    values.requiredString("modelId") in publicModelIds
                            }
                    qualificationOutput.writeText(
                        JsonOutput.prettyPrint(
                            JsonOutput.toJson(
                                qualifications +
                                    mapOf(
                                        "entries" to entries,
                                        "qualifiedModels" to entries.size,
                                        "rejectedModels" to 0,
                                    ),
                            ),
                        ) + "\n",
                        StandardCharsets.UTF_8,
                    )
                }
            }
        }
    }

val generatedSiteDirectory = layout.buildDirectory.dir("site")
tasks.register<Sync>("generateSite") {
    dependsOn(generateSiteCatalog)
    from("site")
    from("media/icons")
    from(generatedSiteCatalog)
    from(generatedCliCatalog) { into("catalog") }
    from(generatedCliCatalogHash) { into("catalog") }
    from(generatedSiteBenchmarks)
    from(generatedSiteQualifications)
    into(generatedSiteDirectory)
    doLast {
        val siteRoot = generatedSiteDirectory.get().asFile.toPath()
        val detailTemplate = siteRoot.resolve("model.html")
        require(Files.isRegularFile(detailTemplate)) {
            "Model detail template is missing: $detailTemplate"
        }
        publicCatalogIds.forEach { id ->
            val route = siteRoot.resolve("models/$id/index.html")
            Files.createDirectories(route.parent)
            Files.copy(detailTemplate, route, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

tasks.register("verifyRemoteCatalogMetadata") {
    group = "verification"
    description =
        "Verify pinned Hugging Face revisions, file sizes, and hashes without downloading weights"
    inputs.file(file("catalog/models.json"))

    doLast {
        val revisions =
            catalogEntries
                .filter { it.sourceId.startsWith("hf://") }
                .groupBy { it.sourceId to it.revision }
                .values
        val executor = Executors.newFixedThreadPool(minOf(8, revisions.size))
        try {
            val futures =
                revisions.map { entries ->
                    executor.submit(
                        Callable {
                            verifyHuggingFaceRevision(entries)
                            entries.size
                        },
                    )
                }
            var verifiedArtifacts = 0
            val failures = mutableListOf<Throwable>()
            futures.forEach { future ->
                try {
                    verifiedArtifacts += future.get()
                } catch (failure: ExecutionException) {
                    failures.add(failure.cause ?: failure)
                }
            }
            require(failures.isEmpty()) {
                failures.joinToString(
                    prefix = "Remote catalog metadata verification failed:\n- ",
                    separator = "\n- ",
                ) { failure -> failure.message ?: failure.javaClass.name }
            }
            println(
                "Verified $verifiedArtifacts artifacts across ${revisions.size} pinned " +
                    "Hugging Face model revisions",
            )
        } finally {
            executor.shutdownNow()
        }
    }
}

val verifyComponentEvidence =
    tasks.register<Exec>("verifyComponentEvidence") {
        group = "verification"
        description = "Verify every qualified composition component against immutable evidence."
        inputs.files(
            componentQualificationCatalogFile,
            file("catalog/models.json"),
            file("tools/component-evidence-gate.mjs"),
        )
        commandLine(
            "node",
            "tools/component-evidence-gate.mjs",
            "--qualifications",
            componentQualificationCatalogFile.path,
            "--models",
            file("catalog/models.json").path,
        )
    }

val verifyCompositionEvidence =
    tasks.register<Exec>("verifyCompositionEvidence") {
        group = "verification"
        description = "Verify every qualified composition against immutable evidence."
        inputs.files(
            file("catalog/compositions.json"),
            file("catalog/models.json"),
            file("tools/composition-evidence-gate.mjs"),
        )
        commandLine(
            "node",
            "tools/composition-evidence-gate.mjs",
            "--compositions",
            file("catalog/compositions.json").path,
            "--models",
            file("catalog/models.json").path,
        )
    }

tasks.register("verifyCatalog") {
    dependsOn(markerJarTasks)
    dependsOn("generateSite")
    dependsOn(testCatalogReportPathValidation)
    dependsOn(testCatalogIntegerValidation)
    dependsOn(verifyComponentEvidence)
    dependsOn(verifyCompositionEvidence)
    doLast {
        // A PUBLISHED COMPOSITION MUST BE PULLABLE.
        //
        // MEASURED 2026-09-23: `modeljars pull harriet` and `modeljars pull granite-answerability`
        // both failed with "Marker has no download URI". The CLI decides a descriptor is a
        // composition from format=composite AND a virtual-model feature, and then resolves it
        // through its members; without the feature it asked for a single file a composition does
        // not have. virtual-model appeared only in the CLI's own test fixtures, so the composite
        // pull path was covered and still broken for every published composition.
        catalogCompositions.forEach { composition ->
            val generated = composition.registryProperties()
            val declared =
                generated
                    .lineSequence()
                    .first { it.startsWith("model.${composition.id}.features=") }
                    .substringAfter('=')
                    .split(",")
            require(declared.contains("virtual-model")) {
                "Composition ${composition.id} must declare virtual-model or the CLI cannot pull it"
            }
            composition.members.forEach { member ->
                require(declared.contains("composition-role:${member.role}=${member.modelId}")) {
                    "Composition ${composition.id} must name its ${member.role} member"
                }
            }
        }
        catalogEntries.zip(markerJarTasks).forEach { (entry, markerTask) ->
            val markerJar = markerTask.get().archiveFile.get().asFile
            require(markerJar.isFile) { "Marker JAR was not generated: $markerJar" }
            ZipFile(markerJar).use { zip ->
                val resource =
                    zip.getEntry("META-INF/modeljars/registry.properties")
                        ?: error("Marker resource missing from $markerJar")
                val metadataResource =
                    zip.getEntry("META-INF/modeljars/model.json")
                        ?: error("Self-describing model metadata missing from $markerJar")
                val performanceResource =
                    zip.getEntry("META-INF/modeljars/performance-v1.properties")
                        ?: error("Performance profile resource missing from $markerJar")
                val performanceMetadataResource =
                    zip.getEntry("META-INF/modeljars/performance-v1.json")
                        ?: error("Performance profile metadata missing from $markerJar")
                val qualificationResource =
                    zip.getEntry("META-INF/modeljars/qualifications-v1.properties")
                        ?: error("Qualification resource missing from $markerJar")
                val qualificationMetadataResource =
                    zip.getEntry("META-INF/modeljars/qualifications-v1.json")
                        ?: error("Qualification metadata missing from $markerJar")
                val componentQualificationResource =
                    zip.getEntry("META-INF/modeljars/component-qualifications-v1.properties")
                        ?: error("Component qualification resource missing from $markerJar")
                val referenceClass =
                    "org/modeljars/catalog/${markerReferenceClassName(entry.id)}.class"
                require(zip.getEntry(referenceClass) != null) {
                    "Generated marker reference class missing from $markerJar: $referenceClass"
                }
                require(zip.getEntry("META-INF/modeljars/benchmarks-v2.json") == null) {
                    "Dynamic benchmark evidence must not be embedded in $markerJar"
                }
                val metadata =
                    zip.getInputStream(metadataResource).bufferedReader(StandardCharsets.UTF_8).use {
                        JsonSlurper().parse(it).stringKeyMap("Marker metadata in $markerJar")
                    }
                require(metadata.requiredString("id") == entry.id) {
                    "Marker metadata ID mismatch in $markerJar"
                }
                val properties = Properties()
                zip.getInputStream(resource).use(properties::load)
                val profileProperties = Properties()
                zip.getInputStream(performanceResource).use(profileProperties::load)
                require(
                    profileProperties.getProperty("modeljars.performance.schemaVersion") == "1",
                ) {
                    "Performance profile schema mismatch in $markerJar"
                }
                val expectedProfiles = performanceProfiles.filter { it.modelId == entry.id }
                expectedProfiles.forEach { profile ->
                    require(
                        profileProperties.getProperty(
                            "profile.${profile.id}.markerCoordinate",
                        ) == entry.markerCoordinate,
                    ) {
                        "Performance profile coordinate mismatch in $markerJar"
                    }
                    require(
                        profileProperties.getProperty("profile.${profile.id}.artifactSha256") ==
                            entry.sha256,
                    ) {
                        "Performance profile SHA-256 mismatch in $markerJar"
                    }
                }
                val profileMetadata =
                    zip.getInputStream(performanceMetadataResource)
                        .bufferedReader(StandardCharsets.UTF_8)
                        .use {
                            JsonSlurper()
                                .parse(it)
                                .stringKeyMap("Performance metadata in $markerJar")
                        }
                require((profileMetadata["schemaVersion"] as? Number)?.toInt() == 1) {
                    "Performance JSON schema mismatch in $markerJar"
                }
                require((profileMetadata["profiles"] as? List<*>)?.size == expectedProfiles.size) {
                    "Performance JSON profile count mismatch in $markerJar"
                }
                val qualificationProperties = Properties()
                zip.getInputStream(qualificationResource).use(qualificationProperties::load)
                val expectedQualifications =
                    requireNotNull(ragQualifications).entries.filter {
                        it.modelId == entry.id
                    }
                require(
                    qualificationProperties.getProperty(
                        "modeljars.qualifications.schemaVersion",
                    ) == "1",
                ) {
                    "Qualification schema mismatch in $markerJar"
                }
                require(
                    qualificationProperties.getProperty(
                        "modeljars.qualifications.qualifiedModels",
                    ) == expectedQualifications.count(CatalogRagQualification::qualified).toString(),
                ) {
                    "Qualification count mismatch in $markerJar"
                }
                expectedQualifications.forEach { qualification ->
                    require(
                        qualificationProperties.getProperty(
                            "qualification.${entry.id}.artifactSha256",
                        ) == entry.sha256,
                    ) {
                        "Qualification SHA-256 mismatch in $markerJar"
                    }
                }
                val qualificationMetadata =
                    zip.getInputStream(qualificationMetadataResource)
                        .bufferedReader(StandardCharsets.UTF_8)
                        .use {
                            JsonSlurper()
                                .parse(it)
                                .stringKeyMap("Qualification metadata in $markerJar")
                        }
                require(
                    (qualificationMetadata["entries"] as? List<*>)?.size ==
                        expectedQualifications.size,
                ) {
                    "Qualification JSON entry count mismatch in $markerJar"
                }
                val componentProperties = Properties()
                zip.getInputStream(componentQualificationResource).use(componentProperties::load)
                val expectedComponentQualifications =
                    requireNotNull(componentQualifications).entries.filter { it.modelId == entry.id }
                require(
                    componentProperties.getProperty(
                        "modeljars.componentQualifications.schemaVersion",
                    ) == "1",
                ) {
                    "Component qualification schema mismatch in $markerJar"
                }
                require(
                    componentProperties.getProperty(
                        "modeljars.componentQualifications.modelsRevision",
                    ) == requireNotNull(componentQualifications).modelsRevision &&
                        componentProperties.getProperty(
                            "modeljars.componentQualifications.evidenceRevision",
                        ) == componentQualifications.evidenceRevision,
                ) {
                    "Component qualification revision binding mismatch in $markerJar"
                }
                require(
                    componentProperties.getProperty(
                        "modeljars.componentQualifications.qualifiedModels",
                    ) ==
                        expectedComponentQualifications
                            .count(CatalogComponentQualification::qualified)
                            .toString(),
                ) {
                    "Component qualification count mismatch in $markerJar"
                }
                require(
                    componentProperties.getProperty(
                        "modeljars.componentQualifications.rejectedModels",
                    ) == expectedComponentQualifications.count { !it.qualified }.toString(),
                ) {
                    "Rejected component qualification count mismatch in $markerJar"
                }
                expectedComponentQualifications.forEach { qualification ->
                    val prefix = "componentQualification.${qualification.modelId}."
                    require(
                        componentProperties.getProperty("${prefix}baseModelId") ==
                            qualification.baseModelId,
                    ) {
                        "Component qualification base ID mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}baseArtifactSha256") ==
                            qualification.baseArtifactSha256,
                    ) {
                        "Component qualification base SHA-256 mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}baseArtifactSizeBytes") ==
                            qualification.baseArtifactSizeBytes.toString(),
                    ) {
                        "Component qualification base size mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}artifactSha256") ==
                            qualification.artifactSha256,
                    ) {
                        "Component qualification artifact SHA-256 mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}backend") ==
                            qualification.backend,
                    ) {
                        "Component qualification backend mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}artifactSizeBytes") ==
                            qualification.artifactSizeBytes.toString(),
                    ) {
                        "Component qualification artifact size mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}artifactBundleSha256") ==
                            qualification.artifactBundleSha256,
                    ) {
                        "Component qualification bundle SHA-256 mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}artifactBundleSizeBytes") ==
                            qualification.artifactBundleSizeBytes.toString(),
                    ) {
                        "Component qualification bundle size mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}minimumSharedPrefixTokens") ==
                            qualification.minimumSharedPrefixTokens.toString(),
                    ) {
                        "Component qualification sharing crossover mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}reportUri") ==
                            qualification.reportUri &&
                            componentProperties.getProperty("${prefix}reportSha256") ==
                                qualification.reportSha256 &&
                            componentProperties.getProperty("${prefix}qualified") ==
                                qualification.qualified.toString(),
                    ) {
                        "Component qualification report binding mismatch in $markerJar"
                    }
                    require(
                        componentProperties.getProperty("${prefix}artifactFile.count") ==
                            qualification.artifactFiles.size.toString(),
                    ) {
                        "Component qualification file count mismatch in $markerJar"
                    }
                    qualification.artifactFiles.forEachIndexed { index, artifactFile ->
                        val filePrefix =
                            "${prefix}artifactFile.${index.toString().padStart(3, '0')}."
                        require(
                            componentProperties.getProperty("${filePrefix}path") == artifactFile.path &&
                                componentProperties.getProperty("${filePrefix}role") == artifactFile.role &&
                                componentProperties.getProperty("${filePrefix}sha256") == artifactFile.sha256 &&
                                componentProperties.getProperty("${filePrefix}sizeBytes") ==
                                    artifactFile.sizeBytes.toString(),
                        ) {
                            "Component qualification file $index mismatch in $markerJar"
                        }
                    }
                }
                require(
                    properties.getProperty("model.${entry.id}.markerCoordinate") ==
                        entry.markerCoordinate,
                ) {
                    "Marker coordinate mismatch in $markerJar"
                }
                require(properties.getProperty("model.${entry.id}.sha256") == entry.sha256) {
                    "Marker SHA-256 mismatch in $markerJar"
                }
                require(properties.getProperty("model.${entry.id}.name") == entry.name) {
                    "Marker display name mismatch in $markerJar"
                }
                entry.dimensions?.let { dimensions ->
                    require(
                        properties.getProperty("model.${entry.id}.dimension.parameterCount") ==
                            dimensions.parameterCount.toString(),
                    ) {
                        "Marker parameter count mismatch in $markerJar"
                    }
                    require(
                        properties.getProperty("model.${entry.id}.dimension.attentionBlockCount") ==
                            dimensions.attentionBlockCount.toString(),
                    ) {
                        "Marker attention block count mismatch in $markerJar"
                    }
                }
                require(
                    properties.getProperty("model.${entry.id}.features") ==
                        entry.features.joinToString(","),
                ) {
                    "Marker features mismatch in $markerJar"
                }
                require(
                    properties.getProperty("model.${entry.id}.classpathResource") ==
                        entry.classpathResource,
                ) {
                    "Marker classpath resource mismatch in $markerJar"
                }
                entry.classpathResource?.let { classpathResource ->
                    val payloadResource =
                        zip.getEntry(classpathResource)
                            ?: error("Bundled payload missing from $markerJar: $classpathResource")
                    val payload = zip.getInputStream(payloadResource).use { it.readAllBytes() }
                    require(payload.size.toLong() == entry.sizeBytes) {
                        "Bundled payload size mismatch in $markerJar"
                    }
                    require(sha256(payload) == entry.sha256) {
                        "Bundled payload SHA-256 mismatch in $markerJar"
                    }
                    if (entry.format == "wordtour-v1") {
                        verifySemanticOrderPayload(entry, payload)
                    }
                }
            }
        }
        ZipFile(aggregateCatalogJar.get().asFile).use { zip ->
            val referenceClasses =
                zip.entries().asSequence()
                    .map { it.name }
                    .filter {
                        it.startsWith("org/modeljars/catalog/") &&
                            it.endsWith(".class")
                    }
                    .toSet()
            val expectedReferenceClasses =
                publicCatalogEntries
                    .map {
                        "org/modeljars/catalog/" +
                            "${markerReferenceClassName(it.id)}.class"
                    }
                    .toSet()
            require(referenceClasses == expectedReferenceClasses) {
                "Aggregate catalog must expose references only for qualified artifacts"
            }
            val componentResource =
                zip.getEntry("META-INF/modeljars/component-qualifications-v1.properties")
                    ?: error("Aggregate catalog is missing component qualifications")
            val componentProperties = Properties()
            zip.getInputStream(componentResource).use(componentProperties::load)
            require(
                componentProperties.getProperty(
                    "modeljars.componentQualifications.qualifiedModels",
                ) == qualifiedComponentQualifications.size.toString(),
            ) {
                "Aggregate component qualification count mismatch"
            }
            val actualComponentRegistry =
                zip.getInputStream(componentResource).use { input ->
                    input.readAllBytes().toString(StandardCharsets.ISO_8859_1)
                }
            val expectedComponentRegistry =
                requireNotNull(componentQualifications)
                    .registryProperties(qualifiedComponentQualifications)
            require(actualComponentRegistry == expectedComponentRegistry) {
                "Aggregate component qualification registry does not exactly match the " +
                    "qualified catalog entries"
            }
        }
        val siteCatalog = generatedSiteCatalog.get().asFile
        require(siteCatalog.isFile) { "Generated site catalog is missing: $siteCatalog" }
        val cliCatalog = generatedCliCatalog.get().asFile
        val cliCatalogHash = generatedCliCatalogHash.get().asFile
        require(cliCatalog.isFile) { "Generated CLI catalog is missing: $cliCatalog" }
        require(cliCatalogHash.isFile) {
            "Generated CLI catalog hash is missing: $cliCatalogHash"
        }
        require(cliCatalogHash.readText(StandardCharsets.US_ASCII).trim() == sha256(cliCatalog.readBytes())) {
            "Generated CLI catalog hash does not match registry.properties"
        }
        val cliCatalogProperties = Properties()
        cliCatalog.inputStream().use(cliCatalogProperties::load)
        val cliCatalogModelIds =
            cliCatalogProperties.stringPropertyNames()
                .asSequence()
                .filter { it.startsWith("model.") }
                .map { it.removePrefix("model.").substringBefore('.') }
                .toSet()
        require(cliCatalogModelIds == runtimeCatalogIds + publicCompositionIds) {
            "Generated CLI catalog must contain qualified artifacts, hidden composition " +
                "components, and compositions"
        }
        val siteModels =
            JsonSlurper().parse(siteCatalog).let { it as? List<*> }
                ?: error("Generated site catalog must contain a model array")
        require(
            siteModels.sumOf { model ->
                val values = model.stringKeyMap("Generated site model")
                (values["performanceProfiles"] as? List<*>)?.size ?: 0
            } == performanceProfiles.count { it.modelId in publicModelIds },
        ) {
            "Generated site catalog performance profile count mismatch"
        }
        require(
            siteModels
                .map { model ->
                    model.stringKeyMap("Generated site model").requiredString("id")
                }
                .toSet() == publicCatalogIds,
        ) {
            "Public site catalog must contain qualified artifacts and compositions"
        }
        val siteBenchmarks = generatedSiteBenchmarks.get().asFile
        require(siteBenchmarks.isFile) {
            "Generated site benchmark metadata is missing: $siteBenchmarks"
        }
        val generatedBenchmarks =
            JsonSlurper()
                .parse(siteBenchmarks)
                .stringKeyMap("Generated site benchmark metadata")
        require(
            (generatedBenchmarks["inferenceComparisons"] as? List<*>)?.size ==
                inferenceComparisons.count {
                    it.requiredString("modelId") in publicModelIds
                },
        ) {
            "Generated site inference comparison count mismatch"
        }
        require(
            generatedBenchmarks["ragComparison"]
                .stringKeyMap("Generated site RAG comparison")["rows"]
                .let { it as? List<*> }
                ?.size == ragRows.size,
        ) {
            "Generated site RAG comparison count mismatch"
        }
        val siteQualifications = generatedSiteQualifications.get().asFile
        require(siteQualifications.isFile) {
            "Generated site qualification metadata is missing: $siteQualifications"
        }
        val generatedQualifications =
            JsonSlurper()
                .parse(siteQualifications)
                .stringKeyMap("Generated site qualification metadata")
        require(
            (generatedQualifications["entries"] as? List<*>)?.size ==
                publicQualifications.size,
        ) {
            "Generated site qualification count mismatch"
        }
        val generatedSite = layout.buildDirectory.dir("site").get().asFile
        publicCatalogIds.forEach { id ->
            val detailRoute = generatedSite.resolve("models/$id/index.html")
            require(detailRoute.isFile) {
                "Generated model detail route is missing: $detailRoute"
            }
        }
        catalogEntries
            .filter { it.id !in publicModelIds }
            .forEach { entry ->
                require(!generatedSite.resolve("models/${entry.id}/index.html").exists()) {
                    "Unqualified model detail route must not be public: ${entry.id}"
                }
            }
        println(
            "Verified ${catalogEntries.size} generated ModelJars markers and " +
                "${publicCatalogEntries.size} qualified model artifacts plus " +
                "${catalogCompositions.size} qualified compositions",
        )
    }
}

fun verifyQualifiedRagEntry(entry: CatalogRagQualification) {
    require(entry.verdict == "QUALIFIED") {
        "Qualified entry has a non-qualified verdict: ${entry.modelId}"
    }
    val latency = listOf(entry.p95RetrievalMillis, entry.p95TtftMillis,
        entry.p95TpotMillis, entry.p95EndToEndMillis)
    require(latency.all { it.isFinite() && it >= 0 }) {
        "Qualified entry has invalid latency evidence: ${entry.modelId}"
    }
    // Match Models RagPerformancePolicy: slower correct models remain qualified with their tier.
    fun within(bounds: List<Double>) = latency.zip(bounds).all { (value, limit) -> value <= limit }
    val measuredTier = when {
        within(listOf(100.0, 1_000.0, 100.0, 5_000.0)) -> "PRODUCTION_READY"
        within(listOf(250.0, 2_000.0, 200.0, 10_000.0)) -> "USABLE"
        else -> "PERFORMANCE_REDUCED"
    }
    require(entry.performanceTier == measuredTier) {
        "Qualified entry performance tier disagrees with measured latency: ${entry.modelId} " +
            "(${entry.performanceTier} != $measuredTier)"
    }
    require(entry.attempts >= 27) {
        "Qualification needs at least 27 measured requests: ${entry.modelId}"
    }
    require(entry.correctAnswerRate >= 0.9) {
        "Qualification quality is below 90%: ${entry.modelId}"
    }
    require(entry.abstentionAccuracy == 1.0) {
        "Qualification abstention accuracy must be 100%: ${entry.modelId}"
    }
    require(entry.modelAnswerRate >= MINIMUM_MODEL_ANSWER_RATE) {
        "Model-answer contribution is below one-third: ${entry.modelId}"
    }
    require(entry.modelAnswerCorrectRate >= MINIMUM_MODEL_ANSWER_CORRECT_RATE) {
        "Accepted model-answer correctness is below 90%: ${entry.modelId}"
    }
}

val testRagLaunchQualificationPolicy = tasks.register("testRagLaunchQualificationPolicy") {
    group = "verification"
    description = "Exercise latency-tier classification and retain every RAG quality floor"
    doLast {
        val seed = requireNotNull(ragQualifications).entries.first { it.qualified }.copy(
            performanceTier = "PRODUCTION_READY", p95RetrievalMillis = 100.0,
            p95TtftMillis = 1_000.0, p95TpotMillis = 100.0, p95EndToEndMillis = 5_000.0)
        verifyQualifiedRagEntry(seed)
        verifyQualifiedRagEntry(seed.copy(performanceTier = "USABLE", p95RetrievalMillis = 250.0,
            p95TtftMillis = 2_000.0, p95TpotMillis = 200.0, p95EndToEndMillis = 10_000.0))
        verifyQualifiedRagEntry(seed.copy(performanceTier = "PERFORMANCE_REDUCED", p95TtftMillis = 2_000.1))
        val rejected = listOf(
            "non-qualified verdict" to seed.copy(verdict = "FAILED_RELATIVE_GATE"),
            "performance tier" to seed.copy(performanceTier = "FAILED_RUNTIME"),
            "performance tier" to seed.copy(performanceTier = "FAILED_QUALITY"),
            "performance tier" to seed.copy(performanceTier = "OFFLINE"),
            "performance tier" to seed.copy(performanceTier = "UNKNOWN"),
            "performance tier" to seed.copy(p95TtftMillis = 2_001.0),
            "invalid latency" to seed.copy(p95TtftMillis = Double.NaN),
            "invalid latency" to seed.copy(p95TpotMillis = Double.POSITIVE_INFINITY),
            "invalid latency" to seed.copy(p95RetrievalMillis = -1.0),
            "27 measured requests" to seed.copy(attempts = 26),
            "quality is below" to seed.copy(correctAnswerRate = 0.89),
            "quality is below" to seed.copy(performanceTier = "PERFORMANCE_REDUCED",
                p95TtftMillis = 5_000.0, correctAnswerRate = 0.89),
            "abstention accuracy" to seed.copy(abstentionAccuracy = 0.9),
            "contribution" to seed.copy(modelAnswerRate = 0.3),
            "model-answer correctness" to seed.copy(modelAnswerCorrectRate = 0.89))
        rejected.forEach { (message, entry) ->
            val failure = runCatching { verifyQualifiedRagEntry(entry) }.exceptionOrNull()
            require(failure is IllegalArgumentException && failure.message.orEmpty().contains(message)) {
                "Qualification mutation must reject $message; got $failure"
            }
        }
        println("Verified three accepted latency tiers and ${rejected.size} rejected qualification mutations")
    }
}

/**
 * The gate a decision qualification must clear to be published.
 *
 * Deliberately not `verifyQualifiedRagEntry` with different field names. There is no latency tier
 * to classify here, because a decision is one non-autoregressive pass and the policy that measured
 * it does not gate on wall clock. There is no 0.9 correctness floor either: a RAG pipeline's 0.9 is
 * against a single right answer, while a decision cohort mixes 2-option and 12-option questions
 * whose chance floors differ by more than that gap, so the only readable quality claim is accuracy
 * against this cohort's own chance.
 *
 * Calibration is checked but never gated on. The tier already carries that finding -- a
 * RANKED_DECISION publishes with its accuracy and exports no confidence quality -- and gating
 * publication on it would withhold a model that measurably decides well because the probability
 * beside the decision is not fitted. What is refused is a tier that claims more than the evidence.
 */
fun verifyQualifiedDecisionEntry(entry: CatalogDecisionQualification) {
    require(entry.publishable) {
        "Published decision entry has an unpublishable tier: ${entry.modelId} (${entry.tier})"
    }
    require(entry.cases >= 100) {
        "Decision qualification needs at least 100 measured cases: ${entry.modelId}"
    }
    val rates = listOf(entry.accuracy, entry.chanceAccuracy)
    require(rates.all { it.isFinite() && it >= 0.0 && it <= 1.0 }) {
        "Decision qualification has invalid accuracy evidence: ${entry.modelId}"
    }
    // Chance, not a fixed floor. The number that makes an accuracy readable is the cohort's own.
    require(entry.accuracy > entry.chanceAccuracy) {
        "Decision accuracy does not beat its chance floor: ${entry.modelId} " +
            "(${entry.accuracy} <= ${entry.chanceAccuracy})"
    }
    require(entry.exportsConfidenceQuality == (entry.tier == "CALIBRATED_DECISION")) {
        "Decision tier and confidence export disagree: ${entry.modelId}"
    }
    require(!(entry.exportsConfidenceQuality && entry.calibrationError.isNaN())) {
        "Decision entry claims a calibrated confidence with no measured calibration error: " +
            entry.modelId
    }
    require(entry.calibrationError.isNaN() || entry.calibrationError >= 0.0) {
        "Decision calibration error must be NaN or non-negative: ${entry.modelId}"
    }
    require(entry.cohort.isNotBlank()) {
        "Decision qualification must name its cohort: ${entry.modelId}"
    }
    require(entry.reportSha256.matches(Regex("[0-9a-f]{64}"))) {
        "Decision qualification report digest is invalid: ${entry.modelId}"
    }
}

val testDecisionLaunchQualificationPolicy =
    tasks.register("testDecisionLaunchQualificationPolicy") {
        group = "verification"
        description = "Exercise every decision publication gate and prove each one rejects"
        doLast {
            // A seed built here rather than read from the manifest: the gate must be exercised
            // whether or not a decision model happens to be in the catalog yet, and a gate that
            // only runs when its data exists is a gate nobody notices has stopped working.
            val seed =
                CatalogDecisionQualification(
                    modelId = "seed_decision_model",
                    tier = "RANKED_DECISION",
                    backend = "pure-java",
                    artifactSha256 = "a".repeat(64),
                    artifactSizeBytes = 449_397_600L,
                    cohort = "JevBench v1.1, MIT, 120 cases",
                    cases = 120,
                    chanceAccuracy = 0.300417,
                    accuracy = 0.783333,
                    calibrationError = 0.16377,
                    uncalibratedBucketsExercised = 0,
                    reportPath = "experiments/decision/report.json",
                    reportSha256 = "b".repeat(64),
                    raw = mapOf("model" to "Seed Decision Model"),
                )
            verifyQualifiedDecisionEntry(seed)
            // Both publishable tiers pass; only the stronger one may export a confidence quality.
            verifyQualifiedDecisionEntry(
                seed.copy(tier = "CALIBRATED_DECISION", calibrationError = 0.08),
            )
            // A cohort that measured no calibration at all still publishes at the weaker tier.
            verifyQualifiedDecisionEntry(seed.copy(calibrationError = Double.NaN))
            val rejected =
                listOf(
                    "unpublishable tier" to seed.copy(tier = "UNQUALIFIED"),
                    "at least 100 measured cases" to seed.copy(cases = 99),
                    "invalid accuracy evidence" to seed.copy(accuracy = Double.NaN),
                    "invalid accuracy evidence" to seed.copy(accuracy = 1.5),
                    "invalid accuracy evidence" to seed.copy(chanceAccuracy = -0.1),
                    "does not beat its chance floor" to seed.copy(accuracy = 0.300417),
                    "does not beat its chance floor" to seed.copy(accuracy = 0.2),
                    "claims a calibrated confidence" to
                        seed.copy(tier = "CALIBRATED_DECISION", calibrationError = Double.NaN),
                    "must be NaN or non-negative" to seed.copy(calibrationError = -0.01),
                    "must name its cohort" to seed.copy(cohort = "  "),
                    "report digest is invalid" to seed.copy(reportSha256 = "not-a-digest"),
                )
            rejected.forEach { (message, entry) ->
                val failure = runCatching { verifyQualifiedDecisionEntry(entry) }.exceptionOrNull()
                require(
                    failure is IllegalArgumentException &&
                        failure.message.orEmpty().contains(message),
                ) {
                    "Decision qualification mutation must reject $message; got $failure"
                }
            }
            // Every published entry in the real manifest, if there is one.
            publicDecisionQualifications.forEach(::verifyQualifiedDecisionEntry)
            println(
                "Verified both publishable decision tiers, ${rejected.size} rejected mutations " +
                    "and ${publicDecisionQualifications.size} published entries",
            )
        }
    }

val verifyLaunchQualifications =
    tasks.register("verifyLaunchQualifications") {
        dependsOn(testRagLaunchQualificationPolicy)
        dependsOn(testDecisionLaunchQualificationPolicy)
        group = "verification"
        description =
            "Fail unless at least 25 distinct upstream models passed the production RAG policy"
        if (qualificationCatalogFile.isFile) {
            inputs.file(qualificationCatalogFile)
        }
        doLast {
            val qualifications =
                requireNotNull(ragQualifications) {
                    "catalog/qualifications.json is required for launch"
                }
            require(qualifications.targetQualifiedModels >= 25) {
                "Launch qualification target must be at least 25"
            }
            require(qualifications.qualifiedModels >= 25) {
                "At least 25 models must qualify; found ${qualifications.qualifiedModels}"
            }
            require(qualifications.policyVersion == PRODUCTION_RAG_POLICY_VERSION) {
                "Launch qualifications must use $PRODUCTION_RAG_POLICY_VERSION"
            }
            val qualified = qualifications.entries.filter(CatalogRagQualification::qualified)
            qualified.forEach(::verifyQualifiedRagEntry)
            val qualifiedModels =
                qualified.map { qualification ->
                    catalogEntries.single { it.id == qualification.modelId }
                }
            val architectureCount =
                qualifiedModels.map(CatalogEntry::architecture).distinct().size
            val domainCount = qualifiedModels.flatMap(CatalogEntry::domains).distinct().size
            val distinctSourceCount =
                qualifiedModels.map(CatalogEntry::sourceId).distinct().size
            require(distinctSourceCount >= qualifications.targetQualifiedModels) {
                "Launch set must contain at least ${qualifications.targetQualifiedModels} " +
                    "distinct upstream models; found $distinctSourceCount"
            }
            require(architectureCount >= 5) {
                "Launch set must cover at least five architectures; found $architectureCount"
            }
            require(domainCount >= 6) {
                "Launch set must cover at least six domains; found $domainCount"
            }
            println(
                "Verified ${qualified.size} production-usable artifacts from " +
                    "$distinctSourceCount upstream models across $architectureCount " +
                    "architectures and $domainCount domains",
            )
        }
    }

val verifyInferenceArchitecture =
    tasks.register("verifyInferenceArchitecture") {
        group = "verification"
        description =
            "Prohibit external-process and remote-service inference in the ModelJars runtime"
        val runtimeSourceDirectories =
            listOf(
                file("modeljars/src/main/java"),
                file("modeljars-core/src/main/java"),
            ) +
                subprojects
                    .filter { it.name.startsWith("modeljars-composite-") }
                    .map { it.file("src/main/java") }
        inputs.files(runtimeSourceDirectories)

        doLast {
            val forbiddenTokens =
                mapOf(
                    "Process" + "Builder(" to "external process launch",
                    "Runtime.getRuntime()." + "exec(" to "external process launch",
                    "127.0.0.1:11434" to "Ollama inference endpoint",
                    "localhost:11434" to "Ollama inference endpoint",
                    "127.0.0.1:8080/completion" to "llama.cpp inference endpoint",
                    "localhost:8080/completion" to "llama.cpp inference endpoint",
                )
            val violations =
                runtimeSourceDirectories
                    .flatMap { directory ->
                        fileTree(directory) { include("**/*.java") }.files
                    }
                    .flatMap { source ->
                        val text = source.readText()
                        forbiddenTokens
                            .filterKeys(text::contains)
                            .values
                            .map { description ->
                                "${source.relativeTo(rootProject.projectDir)}: $description"
                            }
                    }
                    .sorted()
            require(violations.isEmpty()) {
                "ModelJars production inference must stay in process and JVM-owned; " +
                    "external systems are benchmark-only. Violations found:\n" +
                    violations.joinToString("\n") { "  - $it" }
            }
        }
    }

tasks.named("check") {
    dependsOn("verifyCatalog")
    dependsOn(verifyInferenceArchitecture)
    dependsOn(verifyReadmeVersions)
    dependsOn(verifyJvmRuntimePublication)
    dependsOn(verifyQwenChatToolsPublication)
    dependsOn(verifyGraniteAnswerabilityPublication)
    dependsOn(verifyMarkerPublicationIndependence)
}

allprojects {
    tasks.withType<PublishToMavenRepository>().configureEach {
        dependsOn(rootProject.tasks.named("verifyCatalog"))
        if (!name.startsWith("publishMarker")) {
            // Local repositories exercise the unpublished SDK in clean consumers. Only
            // external publication needs the marker's first-publication timestamp; the
            // signed Central bundle retains its separate verifyReleaseBundle gate.
            dependsOn(providers.provider {
                if (repository.url.scheme == "file") emptyList<String>()
                else listOf(":verifyCatalogPublicationTimes")
            })
        }
    }
}

val releaseSigningKey = providers.environmentVariable("GPG_PRIVATE_KEY")
val releaseSigningPassword = providers.environmentVariable("GPG_PASSPHRASE")
val releaseRequested =
    providers.gradleProperty("release").map(String::toBoolean).orElse(false)

gradle.projectsEvaluated {
    subprojects {
        extensions.configure<SigningExtension> {
            isRequired = releaseRequested.get()
            if (releaseSigningKey.isPresent && releaseSigningPassword.isPresent) {
                useInMemoryPgpKeys(releaseSigningKey.get(), releaseSigningPassword.get())
            }
            sign(extensions.getByType<PublishingExtension>().publications)
        }
    }
}

val releaseRepository = layout.buildDirectory.dir("central-repository")
val prepareReleaseRepository =
    tasks.register<Delete>("prepareReleaseRepository") {
        group = "publishing"
        description = "Remove stale files before staging the Maven Central bundle"
        delete(releaseRepository)
    }

val releasePublicationTasks =
    listOf(
        ":modeljars-core:publishMavenPublicationToReleaseBundleRepository",
        ":modeljars-catalog:publishMavenPublicationToReleaseBundleRepository",
        ":modeljars-cli:publishMavenPublicationToReleaseBundleRepository",
        ":modeljars:publishMavenPublicationToReleaseBundleRepository",
    ) +
        if (qwenChatToolsQualified) {
            listOf(
                ":modeljars-composite-qwen3-chat-tools:" +
                    "publishMavenPublicationToReleaseBundleRepository",
            )
        } else {
            emptyList()
        } +
        if (graniteAnswerabilityQualified) {
            listOf(
                ":modeljars-composite-granite-answerability:" +
                    "publishMavenPublicationToReleaseBundleRepository",
            )
        } else {
            emptyList()
        } +
        if (harrietQualified) {
            listOf(
                ":modeljars-composite-harriet:" +
                    "publishMavenPublicationToReleaseBundleRepository",
            )
        } else {
            emptyList()
        }
val modeljarsMarkerIds =
    providers
        .gradleProperty("modeljarsMarkerIds")
        .map { value ->
            value.split(',').map(String::trim).filter(String::isNotEmpty)
        }
        .orElse(emptyList())
        .get()
val duplicateMarkerIds =
    modeljarsMarkerIds.groupingBy(String::toString).eachCount().filterValues { it > 1 }.keys
require(duplicateMarkerIds.isEmpty()) {
    "modeljarsMarkerIds contains duplicates: ${duplicateMarkerIds.sorted().joinToString()}"
}
val selectedMarkerEntries =
    modeljarsMarkerIds.map { id ->
        catalogEntries.singleOrNull { it.id == id }
            ?: error("Unknown modeljarsMarkerIds catalog id: $id")
    }
val markerReleasePublicationTasks =
    selectedMarkerEntries.map { entry ->
        val suffix = taskSuffix(entry.id)
        ":modeljars-catalog:publishMarker${suffix}PublicationToReleaseBundleRepository"
    }
subprojects {
    tasks
        .withType<PublishToMavenRepository>()
        .configureEach {
            if (repository.name == "releaseBundle") {
                dependsOn(prepareReleaseRepository)
            }
        }
}

fun digest(
    path: Path,
    algorithm: String,
): String {
    val messageDigest = MessageDigest.getInstance(algorithm)
    Files.newInputStream(path).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) {
                break
            }
            messageDigest.update(buffer, 0, read)
        }
    }
    return HexFormat.of().formatHex(messageDigest.digest())
}

fun isChecksumFile(path: Path): Boolean =
    path.fileName.toString().let { name ->
        name.endsWith(".md5") ||
            name.endsWith(".sha1") ||
            name.endsWith(".sha256") ||
            name.endsWith(".sha512")
    }

fun generateChecksums(repository: Path) {
    require(Files.isDirectory(repository)) {
        "Release repository was not generated: $repository"
    }
    Files.walk(repository).use { paths ->
        paths
            .filter(Files::isRegularFile)
            .filter { path ->
                val name = path.fileName.toString()
                !name.startsWith("maven-metadata.xml") &&
                    !isChecksumFile(path)
            }.sorted()
            .toList()
            .forEach { artifact ->
                mapOf("SHA-256" to ".sha256", "SHA-512" to ".sha512")
                    .forEach { (algorithm, extension) ->
                        Files.writeString(
                            artifact.resolveSibling(artifact.fileName.toString() + extension),
                            digest(artifact, algorithm) + "\n",
                            StandardCharsets.US_ASCII,
                        )
                    }
            }
    }
    Files.walk(repository).use { paths ->
        paths
            .filter(Files::isRegularFile)
            .filter { it.fileName.toString().startsWith("maven-metadata.xml") }
            .sorted(Comparator.reverseOrder())
            .forEach(Files::delete)
    }
}

val generateReleaseChecksums =
    tasks.register("generateReleaseChecksums") {
        group = "publishing"
        description = "Generate SHA-256 and SHA-512 checksums for every staged release artifact"
        dependsOn(releasePublicationTasks)
        inputs.dir(releaseRepository)

        doLast {
            generateChecksums(releaseRepository.get().asFile.toPath())
        }
    }

val generateMarkerReleaseChecksums =
    tasks.register("generateMarkerReleaseChecksums") {
        group = "publishing"
        description = "Generate checksums for selected model marker publications"
        dependsOn(markerReleasePublicationTasks)
        inputs.dir(releaseRepository)

        doFirst {
            require(selectedMarkerEntries.isNotEmpty()) {
                "markerReleaseBundleZip requires -PmodeljarsMarkerIds=<catalog-id>[,<catalog-id>]"
            }
        }
        doLast {
            generateChecksums(releaseRepository.get().asFile.toPath())
        }
    }

val verifyReleaseBundle =
    tasks.register("verifyReleaseBundle") {
        group = "verification"
        description = "Verify staged signatures, checksums, and Central bundle layout"
        dependsOn(generateReleaseChecksums)
        dependsOn(verifyLaunchQualifications)
        dependsOn(verifyCatalogPublicationTimes)
        inputs.dir(releaseRepository)

        doLast {
            require(releaseRequested.get()) {
                "verifyReleaseBundle requires -Prelease=true"
            }
            require(releaseSigningKey.isPresent && releaseSigningPassword.isPresent) {
                "GPG_PRIVATE_KEY and GPG_PASSPHRASE are required for a release bundle"
            }
            val repository = releaseRepository.get().asFile.toPath()
            Files.walk(repository).use { paths ->
                require(
                    paths
                        .filter(Files::isRegularFile)
                        .noneMatch { path ->
                            val name = path.fileName.toString()
                            name.contains(".md5.") ||
                                name.contains(".sha1.") ||
                                name.contains(".sha256.") ||
                                name.contains(".sha512.")
                        },
                ) {
                    "Release repository must not contain checksums of checksum files"
                }
            }
            val primaryArtifacts =
                Files.walk(repository).use { paths ->
                    paths
                        .filter(Files::isRegularFile)
                        .filter { path ->
                            path.fileName.toString().let { name ->
                                name.endsWith(".jar") ||
                                    name.endsWith(".pom") ||
                                    name.endsWith(".module")
                            }
                        }.sorted()
                        .toList()
                }
            require(primaryArtifacts.isNotEmpty()) {
                "Release repository contains no Maven artifacts"
            }
            primaryArtifacts.forEach { artifact ->
                val name = artifact.fileName.toString()
                val signature = artifact.resolveSibling("$name.asc")
                require(Files.isRegularFile(signature) && Files.size(signature) > 0) {
                    "OpenPGP signature is missing for $artifact"
                }
            }
            Files.walk(repository).use { paths ->
                paths
                    .filter(Files::isRegularFile)
                    .filter { path ->
                        !isChecksumFile(path)
                    }.forEach { artifact ->
                        mapOf("SHA-256" to ".sha256", "SHA-512" to ".sha512")
                            .forEach { (algorithm, extension) ->
                                val checksum =
                                    artifact.resolveSibling(
                                        artifact.fileName.toString() + extension,
                                    )
                                require(Files.isRegularFile(checksum)) {
                                    "$algorithm checksum is missing for $artifact"
                                }
                                require(
                                    Files.readString(checksum, StandardCharsets.US_ASCII).trim() ==
                                        digest(artifact, algorithm),
                                ) {
                                    "$algorithm checksum does not match $artifact"
                                }
                            }
                    }
            }
        }
    }

val verifyMarkerReleaseBundle =
    tasks.register("verifyMarkerReleaseBundle") {
        group = "verification"
        description = "Verify a signed Central bundle containing only selected model markers"
        dependsOn(generateMarkerReleaseChecksums)
        inputs.dir(releaseRepository)

        doLast {
            require(releaseRequested.get()) {
                "verifyMarkerReleaseBundle requires -Prelease=true"
            }
            require(releaseSigningKey.isPresent && releaseSigningPassword.isPresent) {
                "GPG_PRIVATE_KEY and GPG_PASSPHRASE are required for a marker release bundle"
            }
            val repository = releaseRepository.get().asFile.toPath()
            val expectedCoordinates =
                selectedMarkerEntries
                    .map { Triple(it.groupId, it.artifactId, it.markerVersion) }
                    .toSet()
            require(expectedCoordinates.isNotEmpty()) {
                "No model marker publications were selected"
            }

            val documentBuilderFactory = DocumentBuilderFactory.newInstance()
            documentBuilderFactory.setFeature(
                "http://apache.org/xml/features/disallow-doctype-decl",
                true,
            )
            val poms =
                Files.walk(repository).use { paths ->
                    paths
                        .filter(Files::isRegularFile)
                        .filter { it.fileName.toString().endsWith(".pom") }
                        .sorted()
                        .toList()
                }
            val actualCoordinates =
                poms.map { pom ->
                    val document = documentBuilderFactory.newDocumentBuilder().parse(pom.toFile())
                    require(document.getElementsByTagName("dependency").length == 0) {
                        "Model marker POM must not contain runtime dependencies: $pom"
                    }
                    val project = document.documentElement
                    fun text(name: String): String =
                        project.getElementsByTagName(name).item(0)?.textContent
                            ?: error("Marker POM is missing <$name>: $pom")
                    Triple(text("groupId"), text("artifactId"), text("version"))
                }.toSet()
            require(actualCoordinates == expectedCoordinates) {
                "Marker release bundle coordinates differ: " +
                    "expected=$expectedCoordinates, actual=$actualCoordinates"
            }

            val primaryArtifacts =
                Files.walk(repository).use { paths ->
                    paths
                        .filter(Files::isRegularFile)
                        .filter { path ->
                            path.fileName.toString().let { name ->
                                name.endsWith(".jar") ||
                                    name.endsWith(".pom") ||
                                    name.endsWith(".module")
                            }
                        }.sorted()
                        .toList()
                }
            require(primaryArtifacts.isNotEmpty()) {
                "Marker release repository contains no Maven artifacts"
            }
            primaryArtifacts.forEach { artifact ->
                val signature = artifact.resolveSibling("${artifact.fileName}.asc")
                require(Files.isRegularFile(signature) && Files.size(signature) > 0) {
                    "OpenPGP signature is missing for $artifact"
                }
            }
            Files.walk(repository).use { paths ->
                paths
                    .filter(Files::isRegularFile)
                    .filter { !isChecksumFile(it) }
                    .forEach { artifact ->
                        mapOf("SHA-256" to ".sha256", "SHA-512" to ".sha512")
                            .forEach { (algorithm, extension) ->
                                val checksum =
                                    artifact.resolveSibling(
                                        artifact.fileName.toString() + extension,
                                    )
                                require(Files.isRegularFile(checksum)) {
                                    "$algorithm checksum is missing for $artifact"
                                }
                                require(
                                    Files.readString(checksum, StandardCharsets.US_ASCII).trim() ==
                                        digest(artifact, algorithm),
                                ) {
                                    "$algorithm checksum does not match $artifact"
                                }
                            }
                    }
            }
        }
    }

val releaseBundleZip =
    tasks.register<Zip>("releaseBundleZip") {
        group = "publishing"
        description = "Create the verified USER_MANAGED Maven Central deployment bundle"
        dependsOn(verifyReleaseBundle)
        from(releaseRepository)
        destinationDirectory.set(layout.buildDirectory.dir("release"))
        archiveFileName.set("modeljars-central-bundle.zip")
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

tasks.register<Zip>("markerReleaseBundleZip") {
    group = "publishing"
    description = "Create a verified Central bundle for selected model marker artifacts"
    dependsOn(verifyMarkerReleaseBundle)
    from(releaseRepository)
    destinationDirectory.set(layout.buildDirectory.dir("release"))
    archiveFileName.set("modeljars-marker-bundle.zip")
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

// Catalog support is checked against resolved binaries, independently of sibling source trees.
val runtimeSupportInput = layout.buildDirectory.file("reports/runtime-support/resolved.json")
project(":modeljars") {
    val writeRuntimeSupportInput by tasks.registering {
        val runtimeClasspath = configurations.named("runtimeClasspath")
        inputs.files(runtimeClasspath).withPropertyName("runtimeClasspath")
        outputs.file(runtimeSupportInput)
        outputs.upToDateWhen { false }
        doLast {
            val artifacts = runtimeClasspath.get()
                .resolvedConfiguration.resolvedArtifacts.map {
                    mapOf("group" to it.moduleVersion.id.group,
                        "module" to it.moduleVersion.id.name,
                        "version" to it.moduleVersion.id.version,
                        "file" to it.file.absolutePath)
                }
            val output = runtimeSupportInput.get().asFile
            output.parentFile.mkdirs()
            output.writeText(JsonOutput.toJson(artifacts) + "\n")
        }
    }
}
val verifyQualificationRuntimeCompatibility by tasks.registering(Exec::class) {
    group = "verification"
    description = "Verify catalog capability requirements against the resolved Models artifacts"
    dependsOn(":modeljars:writeRuntimeSupportInput")
    commandLine("python3", "tools/runtime-support.py", "--resolved", runtimeSupportInput.get().asFile,
        "--output", layout.buildDirectory.file("reports/runtime-support/verified.json").get().asFile)
}
tasks.named("check") { dependsOn(verifyQualificationRuntimeCompatibility) }
tasks.named("verifyReleaseBundle") { dependsOn(verifyQualificationRuntimeCompatibility) }

extra["javaAIFamily"] = "modeljars"
extra["javaAIReleaseVersions"] = mapOf(
    "vectors" to providers.gradleProperty("vectorsVersion").get(),
    "models" to modelsVersion,
    "modeljars" to project.version.toString()
)
extra["javaAIPublishedProjects"] = releasePublicationTasks.map { project(":" + it.split(':')[1]) }.distinct()
apply(from = "gradle/dependency-policy.gradle")
subprojects {
    dependencyLocking { lockAllConfigurations() }
}
val verifyPublishedConsumerGraph by tasks.registering(Exec::class) {
    group = "verification"
    description = "Consume each release publication with clean Maven and Gradle graphs"
    dependsOn("verifyReleaseTrain", releasePublicationTasks)
    commandLine("python3", "scripts/verify-maven-runtime.py", "--repository", "build/central-repository")
}
tasks.named("verifyReleaseBundle") { dependsOn(verifyPublishedConsumerGraph) }

// Isolated, hash-recordable runtime payload for pre-merge vision qualification.
// Release dependency verification remains unchanged and still rejects source substitution.
project(":modeljars") {
    val reasoningAuditDependencies = configurations.create("reasoningAuditDependencies") {
        isCanBeConsumed = false
        isCanBeResolved = true
    }
    dependencies.add(reasoningAuditDependencies.name,
        "com.fasterxml.jackson.core:jackson-databind:$sharedJacksonVersion")
    tasks.register<Sync>("stageReasoningQualificationRuntime") {
        group = "verification"
        description = "Stage the candidate runtime and catalog for the reasoning display audit"
        dependsOn(rootProject.tasks.named("verifyReleaseTrain"))
        from(configurations.named("runtimeClasspath"))
        from(reasoningAuditDependencies)
        from(tasks.named("jar"))
        from(project(":modeljars-catalog").tasks.named("jar"))
        into(rootProject.layout.buildDirectory.dir("reasoning-qualification-runtime/lib"))
    }

    tasks.register<Sync>("stageVisionQualificationRuntime") {
        group = "verification"
        description = "Stage the exact runtime for remote vision qualification"
        from(configurations.named("runtimeClasspath"))
        from(tasks.named("jar"))
        into(rootProject.layout.buildDirectory.dir("vision-qualification-runtime/lib"))
    }
}
