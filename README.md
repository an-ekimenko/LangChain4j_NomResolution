# LangChain4j_NomResolution

**Hybrid RAG service for Master Data Management (MDM) nomenclature resolution built on Java, LangChain4j, Docker Qdrant, local Ollama, and Google Guice 7.**

Maps raw 1C ERP product and fuel names into canonical MDM catalogs (`MDMNomenclature` and `NomenclatureOil`) by fusing an in-memory sparse IDF index with dense vector search in **Docker Qdrant**, deterministic domain guardrails, and an **LLM-as-a-Judge** pipeline (`qwen2.5:7b`).

---

## 🎯 Business Context & Data Flow Architecture

### The Problem
Accounting records from 1C ERP arrive with inconsistent word order, abbreviations, typos, and missing classifier codes (`CGI` is `NULL` in nearly 50% of records). Furthermore, new unnormalized names often appear in staging views several days *before* the corresponding canonical card is registered in MDM.

## The Solution: Non-Destructive Retrieve-and-Verify Entity Resolution

Instead of mutating source views, the service maintains a centralized mapping dictionary (`MDM_Nomenclature_Dictionary`) built around a two-stage **Retrieve-and-Verify** pattern (`bge-m3` + `qwen2.5:7b`), where each model handles a strictly scoped task and compensates for the other's weaknesses:

1. **Candidate Retrieval (`NomenclatureIndex` & `QdrantSemanticRetriever`):** Indexes ~1 million canonical goods (`dbo.MDMNomenclature`) and active fuel items (`MDM.NomenclatureOil`) using an in-memory inverted IDF index (45% IDF Dice + 30% Jaro-Winkler + 25% numeric consistency + soft CGI boost) paired with broad semantic vector search in Docker Qdrant (`bge-m3` embeddings) to filter the catalog down to top-K candidates.
2. **Shortlist Fusion & Noise Filtering (`NomenclatureResolutionService`):** Merges sparse and dense shortlists—boosting overlapping candidates via `sparse * (1 - denseWeight) + dense * denseWeight` (`denseWeight = 0.35` by default in `config/properties.yaml`). Exact normalized matches (`score == 1.0`) pass via fast-path, while candidates whose top score falls below `needs_review_min_score` (`0.70`) are immediately discarded as `REJECTED` without spending LLM inference resources.
3. **LLM-as-a-Judge Verification (`NomenclatureVerifierAgent`):** Routes 1 raw item alongside 5–10 top candidates into a single context window of local Ollama (`qwen2.5:7b` in compact JSON mode). Unlike `bge-m3`, `qwen2.5:7b` applies cross-item self-attention across every word, unit, and number against strict `SYSTEM_PROMPT` rules to emit `MATCH`, `UNCERTAIN`, or `NO_MATCH`.
4. **Deterministic Post-LLM Guardrails & Deferred Re-Evaluation:** Even if `qwen2.5:7b` hallucinates a match or outputs an invalid candidate index, deterministic packaging/label collision blocks (e.g., preventing *"Контрэтикетка Керосин 200 л"* from matching *"Керосин КО-200л."*) and the `auto_verify_min_score` (`0.76`) threshold intercept errors or route ambiguous records to `NEEDS_REVIEW`. Records marked `REJECTED` are automatically re-evaluated on subsequent runs as new MDM items appear, whereas `MANUALLY_REJECTED` entries remain permanently ignored.

## Hybrid RAG Pipeline Overview

1. **Sparse Lexical Retrieval (`NomenclatureIndex`):** Scores exact article codes, physical dimensions, and Russian word stems across ~652k catalog records using a weighted composite metric (45% IDF Dice + 30% Jaro-Winkler + 25% numeric/grade consistency + CGI boost).
2. **Dense Semantic Search (Docker Qdrant):** Performs broad semantic filtering via cosine similarity over `bge-m3` embeddings when 1C entries rely on synonyms or non-standard phrasing with low lexical overlap.
3. **Candidate Fusion & Early Cutoff:** Blends sparse and dense scores (`sparse * (1 - denseWeight) + dense * denseWeight`, default `denseWeight = 0.35`), fast-paths exact matches (`1.0`), and drops weak noise below `needs_review_min_score` (`0.70`) before LLM invocation.
4. **Targeted LLM Audit & Guardrails:** Evaluates the top 5–10 candidates simultaneously in `qwen2.5:7b` via self-attention, then enforces packaging/label collision guards and the `auto_verify_min_score` (`0.76`) threshold before committing to `MDM_Nomenclature_Dictionary`.

```text
[1C ERP Views] ──► Filter Active/Approved/Manual ──► [Hybrid Retrieval]
                                                      ├─ Sparse: In-Memory IDF Index
                                                      └─ Dense : Docker Qdrant Vectors
                                                               │
                                                               ▼
                                          [Guardrails + Ollama LLM Judge (JSON)]
                                            ├─ AUTO_VERIFIED
                                            ├─ NEEDS_REVIEW
                                            └─ REJECTED (auto-retried later)
                                                               │
                                                               ▼
                                              [MDM_Nomenclature_Dictionary]
```
### Core Storage Entities

* **`[1c_catalog].[schema].[MDMNomenclature]`**: Canonical general goods catalog, mapped to `IdMDM`.
* **`[1c_catalog].[schema].[NomenclatureOil]`**: Canonical fuel/petroleum catalog, mapped to `IdMDMNomenclatureOil`.
* **Vector Store (Docker Qdrant)**: Cosine vector collection (`mdm_nomenclature`) storing dense `bge-m3` embeddings for semantic candidate lookup.
* **`[etl_catalog].[schema].[MDM_Nomenclature_Dictionary]`**: Target resolution dictionary storing `RawName` (PK), `Status`, `IdMDM`, `IdMDMNomenclatureOil` (mutually exclusive; unused side set to `0`), and `CandidateName`.

### 🛡 Key Engineering Features

* **5-State Governance Lifecycle (`DictionaryStatus`)**:
  * `AUTO_VERIFIED` — passed fast-path exact match or confirmed by the LLM judge above `auto_verify_min_score`.
  * `NEEDS_REVIEW` — quarantined due to ambiguity or LLM failure fallback; awaits MDM engineer review.
  * `APPROVED` — manually confirmed by an MDM engineer.
  * `REJECTED` — automated temporary rejection when no canonical match exists yet; automatically re-evaluated on subsequent runs to catch newly created MDM catalog items.
  * `MANUALLY_REJECTED` — permanent manual rejection by an MDM engineer; never re-evaluated automatically.
* **Lock-Free In-Memory Search Engine (`NomenclatureIndex` & `IndexSnapshot`)**:
  * Indexes ~652,000 goods and fuel items into an immutable `IndexSnapshot` swapped atomically via `volatile`.
  * Uses a two-stage pipeline: **Stage 1** accumulates Inverse Document Frequency (IDF) weights across compact primitive `int[]` posting lists (with a soft CGI boost when classifier codes match), followed by **Stage 2** hybrid reranking (45% weighted IDF Dice token overlap + 30% Jaro-Winkler similarity + 25% numeric/grade consistency).
* **Domain-Aware Text Normalization & Stemming (`TextNormalizer`)**:
  * Normalizes case, `ё -> е`, and dimension separators (`12х50` / `12*50` -> `12x50`), preserves decimal dots strictly between digits (`1.5`), splits letter-digit boundaries (`М12х50` -> `м 12 x 50`, `АИ92` -> `аи 92`), and applies lightweight Russian inflectional stemming for Cyrillic words `>= 5` chars (e.g., `"ступица"` / `"ступицы"` -> `"ступиц"`).
* **Self-Discovering Stop-Word Dictionary (`StopWordsProvider`)**:
  * Externalizes accounting noise tokens into `config/stop-words.yml` and logs the top-N most frequent catalog tokens (`df` and `idf` stats) in ready-to-copy YAML list format to `logs/stop-words-candidates.log`.
* **Deterministic Packaging & Label Guardrails**:
  * Blocks false matches between packaging/labels (`этикетк`, `контрэтикетк`, `наклейк`, `стикер`, `крышк`, `упаковк`, etc.) and the underlying product (e.g., `"Контрэтикетка Керосин 200 л"` is blocked from matching `"Керосин КО-200л."`), even if the LLM hallucinates a `MATCH`.
* **Resilient LLM Inference & Checkpoint Persistence**:
  * Sanitizes quotes and backslashes in raw 1C names before prompt construction, enforces compact JSON responses (`repeatPenalty`, `numPredict`), routes unparseable LLM batches to `NEEDS_REVIEW` fallback instead of dropping candidates, and persists database checkpoints (`db_checkpoint_size`) via `HibernateBatchExecutor` with monotonic-clock exponential backoff and jitter.
* **Resumable & Fault-Tolerant Qdrant Catalog Sync (`QdrantSemanticRetriever`):**
  - Synchronizes ~652,000 normalized catalog entries into Docker Qdrant using deterministic UUIDs (`GOODS:<id>` / `OIL:<id>`) and safe default micro-batches (`upsert_batch_size: 32`) tailored for local `bge-m3` memory budgets.
  - Performs fast metadata-only existence checks (`retrieveAsync`) before invoking Ollama, skipping already indexed points so interrupted bulk syncs resume within seconds instead of re-embedding the entire catalog.
  - Validates vector dimensions (`dim == 1024`) on both upsert and search paths, applies per-batch exponential backoff retries to survive transient Ollama runner restarts, and degrades gracefully to sparse-only retrieval when Qdrant/Ollama is unavailable.

### 📂 Project Structure & Component Responsibilities

```text
LangChain4j_NomResolution/
|-- config/      # External YAML configs, Hibernate XML, and stop-word dictionary
|-- exchange/    # YAML execution status receipts (result.yaml)
|-- logs/        # Runtime logs (commons.log, p6spy.log, stop-words-candidates.log)
\-- src/main/java/by/beloil/ai/mdm/
    |-- config/      # AppConfig (incl. QdrantConfig), AppPathResolver, StopWordsProvider, AIProxyModule
    |-- retrieval/   # NomenclatureIndex, QdrantSemanticRetriever, TextNormalizer, CandidateMatch, CatalogType
    |-- llm/         # NomenclatureVerifierAgent, VerificationRequest, VerificationBatchResponse
    |-- model/       # NomenclatureDictEntity, DictionaryStatus, CanonicalGoodsItem, CanonicalOilItem, RawNomenclatureItem
    |-- repository/  # NomenclatureRepository (catalog loading, delta + REJECTED union)
    |-- hibernate/   # HibernateBatchExecutor (batching, cache flush/clear & exponential backoff)
    |-- service/     # NomenclatureResolutionService (hybrid retrieval fusion & guardrails)
    \-- MainLauncher_Nom.java
```
#### Component Responsibilities

* **Entry Point**
  * ***MainLauncher_Nom***: CLI orchestrator (default `32h` delta vs. `fsv` full backfill), Guice bootstrap, graceful `SessionFactory` shutdown, and `exchange/result.yaml` receipt writer.
* **Configuration & DI (`config/`)**
  * ***AppConfig***: Strongly-typed YAML configuration model covering SQL views, matching thresholds, retry budgets, Ollama LLM, and Qdrant settings.
  * ***AIProxyModule***: Google Guice module wiring `AppConfig`, Hibernate `SessionFactory`, `OllamaChatModel` (JSON mode), `OllamaEmbeddingModel`, and `QdrantEmbeddingStore`.
  * ***AppPathResolver***: Resolves external `config/`, `logs/`, and `exchange/` paths consistently across packaged JAR and IDE runs.
  * ***StopWordsProvider***: Loads and normalizes domain stop words from `config/stop-words.yml` with graceful fallback.
* **Hybrid Retrieval & NLP (`retrieval/`)**
  * ***NomenclatureIndex***: Lock-free in-memory inverted IDF index with `O(1)` exact-match fast-path and multi-factor hybrid reranking (IDF Dice + Jaro-Winkler + numeric Jaccard + CGI boost).
  * ***QdrantSemanticRetriever***: Dense vector search and resumable sync client backed by Docker Qdrant and Ollama embeddings (`bge-m3`), featuring metadata-only `retrieveAsync` deduplication, vector dimension validation (`dim == 1024`), exponential backoff batch retries, and sparse-only fallback.
  * ***TextNormalizer***: Domain-aware normalizer separating letter-digit boundaries (`М12х50` -> `м 12 x 50`), preserving decimal points, and applying light Russian inflectional stemming.
  * ***CandidateMatch*** & ***CatalogType***: Immutable candidate DTO and catalog discriminator (`GOODS` vs. `OIL`).
* **LLM-as-a-Judge (`llm/`)**
  * ***NomenclatureVerifierAgent***: Batched LangChain4j judge enforcing strict technical/packaging matching rules, prompt sanitization, and candidate index bounds checking.
  * ***VerificationRequest*** & ***VerificationBatchResponse***: Structured input/output contracts for deterministic JSON inference.
* **Orchestration & Persistence (`service/`, `repository/`, `hibernate/`, `model/`)**
  * ***NomenclatureResolutionService***: Coordinates hybrid candidate fusion, fast-path bypasses, LLM batching, packaging/label guardrails, and DB checkpoints.
  * ***NomenclatureRepository***: Native SQL streaming loader for canonical catalogs and delta/`REJECTED` union queries.
  * ***HibernateBatchExecutor***: Transactional batch merge executor with periodic `flush()`/`clear()` and monotonic exponential backoff with jitter.
  * ***NomenclatureDictEntity*** & `DictionaryStatus`: JPA entity with mutually exclusive `IdMDM` / `IdMDMNomenclatureOil` invariants and 5-state moderation lifecycle.

### 🛠 Tech Stack

* **Core & DI**: Java 17+, Google Guice 7 (`7.0.0`), Lombok
* **AI, Embeddings & Vector DB**: LangChain4j (`1.0.0-beta2`), Ollama (`qwen2.5:7b` LLM-as-a-Judge in JSON mode; `bge-m3` embeddings), Docker Qdrant (`langchain4j-qdrant`, gRPC)
* **Hybrid Search & NLP Metrics**: In-Memory Inverted IDF Index, Custom Russian Stemmer, Apache Commons Text (`JaroWinklerSimilarity`)
* **Persistence & Pooling**: Hibernate ORM 6 (`6.4.4.Final`), HikariCP, MS SQL Server JDBC, P6Spy
* **Serialization & Logging**: Jackson YAML, Log4j2 / SLF4J
* **Testing**: JUnit 5 (Jupiter), Mockito

### 🚀 Setup & Execution

#### 1. Prerequisites

* **Java**: JDK 17+
* **Build Tool**: Apache Maven 3.8+
* **Database**: MS SQL Server
* **Vector Database**: Docker with Qdrant (`qdrant/qdrant`)
* **LLM Runtime**: Ollama with judge and embedding models pulled locally:

```bash
ollama pull qwen2.5:7b
ollama pull bge-m3 # or your configured embedding model
```
#### 2. Configuration

Copy the template files inside `config/` and remove the `.dist` suffix:

* `config/Hibernate.cfg.xml` — database host, credentials, and HikariCP settings.
* `config/properties.yaml` — source view names, similarity thresholds, batch sizes, Qdrant, and Ollama settings.
* `config/stop-words.yml` — domain stop-word list for token filtering.

#### 3. Build & Run

```bash
# Run unit tests
mvn test

# Package JAR into project root and copy dependencies to ../dependencies/
mvn clean package

# Start Qdrant vector storage
docker run -d -p 6333:6333 -p 6334:6334 qdrant/qdrant

# Run incremental mode (32-hour delta + automated REJECTED re-evaluation)
java -jar LangChain4j_NomResolution.jar

# Run full historical backfill mode (since 2024)
java -jar LangChain4j_NomResolution.jar fsv
```

### 🧪 Testing

The test suite (JUnit 5 + Mockito) covers index ranking, stemming, and domain guardrails:

* **`NomenclatureIndexTest`**: Verifies hybrid IDF + Jaro-Winkler + numeric ranking on complex industrial parts (e.g., `"ТО-28А.02.00.940 Диск Д-260 (резинка+цельная ступица)..."` -> `IdMDM=631679`) while penalizing mismatched drawing or engine codes.
* **`NomenclatureResolutionServiceTest`**: Validates full pipeline orchestration, packaging/label conflict guardrails (blocking `"Контрэтикетка Керосин 200 л"` from matching `"Керосин КО-200л."` even under LLM `MATCH` hallucinations), `AUTO_VERIFIED` approval for valid article suffix variants (`DC108-72` -> `DC108-35`), and semantic candidate retrieval through Qdrant (`shouldRetrieveAndResolveCandidateViaQdrantSemanticSearch`, e.g., `"Омывайка зимняя -20C 4л"` -> `"Жидкость стеклоомывающая низкозамерзающая -20 4 л"`) when lexical overlap is absent.


### 📋 Execution Receipt (`exchange/result.yaml`)

Upon completion, the application writes a status receipt for external job schedulers (Airflow / Control-M):

```yaml
status: "SUCCESS"
timestamp: "2026-12-17T13:55:00"
records_upserted: 142
duration_ms: 18450

