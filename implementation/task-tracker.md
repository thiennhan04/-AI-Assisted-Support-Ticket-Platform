# Theo dõi task triển khai

Cập nhật lần cuối: 2026-12-28

Milestone hiện tại: **DD-404 – Bảo vệ provider và theo dõi chi phí**

Đổi tên ngày 2026-12-25: module `ai-processing-service`, main class `AiProcessingApplication`,
Worker dùng `AI_PROCESSING_URL`/`worker.processing-url`. Port, DB, API, queue và migration cũ giữ nguyên.
Tên producer event mới và subject Knowledge service JWT đã đồng bộ; Ticket vẫn nhận producer cũ cho backlog.
Đã kiểm chứng refactor đổi tên ngày 2026-12-25: offline clean verify bốn module liên quan PASS,
234 test, không lỗi/skipped (Ticket 14 unit/security + 44 IT, AI Processing 38 + 36,
Knowledge 60 + 29, Worker 4 + 9). Bao gồm producer mới, backlog producer cũ và từ chối producer lạ.
JAR dùng đúng Start-Class `com.portfolio.ai.AiProcessingApplication`; migration V001/V002 giữ nguyên.
Lượt root verify ban đầu bị lỗi timeout khi khởi động RabbitMQ; lượt verify tiếp tục buổi tối đã PASS.
Khi chạy IDE cần Reload Maven và cập nhật Run Configuration;
Worker đổi cấu hình URL cũ sang `AI_PROCESSING_URL`/`worker.processing-url`.

Ngày 3: [Tự động hóa yêu cầu analysis](day-3-analysis-workflow.md).
API request, snapshot/outbox/audit và Worker nhận yêu cầu explicit với retry/DLQ đã triển khai,
commit/push theo yêu cầu ngày 2026-12-25. Kiểm thử ngày 2026-12-06 tại ba module: Ticket 14 unit/security + 42 IT, AI 38 unit/security + 36 IT,
Worker 4 unit + 9 IT: 143 test PASS, không lỗi/skipped.
Smoke bốn service thật và PostgreSQL/RabbitMQ/Redis tạm riêng PASS: request → Worker → job/execute → result,
gửi lại chỉ một model call, sửa nội dung tạo job mới và stale, không ghi đè priority. Đã sửa constructor injection
của TicketOutboxPublisher khi bật thật và bổ sung unit test hồi quy. Không thay đổi DB local.
Không đánh dấu toàn bộ DD-501/502 hoàn tất: draft, knowledge, reconciliation và recovery còn thiếu.

Hoàn thành đã commit/push: **17/24 task (71%)**

File này theo dõi trạng thái bàn giao. Xem `backlog.md` để biết yêu cầu và acceptance criteria gốc; không thay thế các yêu cầu đó bằng bản tóm tắt này.

## Chú thích trạng thái

- `[x]` Đã hoàn thành, kiểm thử, viết tài liệu, commit và push.
- `[~]` Đang thực hiện hoặc đã kiểm thử nhưng chưa commit/push.
- `[ ]` Chưa bắt đầu.
- `[!]` Bị chặn hoặc cần quyết định.

## Task hiện tại

### DD-404 – Bảo vệ provider và theo dõi chi phí

Trạng thái: `[x]` Đã triển khai và kiểm thử ngày 2026-12-27; bàn giao commit/push theo yêu cầu ngày 2026-12-28.

- Timeout, retry có điều kiện an toàn, circuit breaker và pool hữu hạn dùng chung cho analysis/draft.
- Token vào/ra/cache, thời gian provider, chi phí ước tính và ledger từng physical attempt.
- Giữ chỗ ngân sách tenant/ngày UTC trong PostgreSQL, mirror Redis có version; hết ngân sách không gọi provider.
- Fake mặc định; HTTP gateway có contract riêng, không gọi API trả phí trong test.
- Giữ FAILED/BUDGET_EXCEEDED cho tương thích state machine. Recovery job RUNNING và đối soát hóa đơn bỏ dở chưa thuộc DD-404.
- Hướng dẫn dễ đọc: [DD-404](dd-404-model-protection.md).
- Root offline `clean verify` trên bản sao source tách khỏi output IDE PASS: **327 test**, không lỗi/failure/skipped.
  Identity 11 unit + 20 IT; Ticket 14 + 44; AI Processing 69 + 67; Knowledge 60 + 29; Worker 4 + 9.
- 30 test mới: 12 policy, 6 HTTP gateway và 12 budget IT. Giữ kiểm tra rollback: phí đã gọi vẫn tồn tại
  khi transaction finish/outbox bị rollback. Không gọi model trả phí hoặc ghi DB local.
- Đối chiếu hash 334 file Java/SQL/YAML/build với bản kiểm thử: không khác biệt. Log `.local/dd404-root-verify.log`.
  Lượt trước bị Docker tắt/RabbitMQ khởi động quá chậm không được tính là PASS; đã tăng startup timeout của test AnalysisIT và chạy lại toàn bộ.

### DD-403 – Bản nháp dựa trên tri thức

Trạng thái: `[x]` Đã triển khai và kiểm thử ngày 2026-12-25; bàn giao commit/push theo yêu cầu ngày 2026-12-27.

- Execute DRAFT_REPLY dùng cơ chế job/prompt snapshot/outbox hiện có.
- Knowledge HTTP kèm service identity riêng, tenant và người dùng; roles lấy từ Identity.
- Kiểm tra citation theo chunk/document đã truy xuất; luôn cần người duyệt.
- Tạo/xem/chạy draft chỉ cho AGENT/ADMIN trong signed delegation; input không được cấp quyền.
- Không có nguồn phù hợp: NO_KNOWLEDGE và không gọi model; lỗi dependency không giả làm không có nguồn.
- Migration AI V003 thêm prompt độc lập, không sửa migration hoặc prompt đã phát hành.
- Chưa bao gồm API draft public, Worker draft consumer, Ticket draft projection/phê duyệt (DD-501/502/503).
- Hướng dẫn cấu hình, Postman và thứ tự đọc: [DD-403](dd-403-grounded-draft.md).
- Kiểm chứng offline trên bản sao source tách khỏi output IDE: root clean verify PASS;
  sau bổ sung chuyển tiếp trace context, verify lại AI Processing PASS. Tổng báo cáo cuối cùng: **297 test**,
  0 lỗi/failure/skipped (Identity 11 unit + 20 IT; Ticket 14 + 44; AI Processing 51 + 55;
  Knowledge 60 + 29; Worker 4 + 9). 19 IT mới kiểm tra draft, 7 test HTTP Knowledge và 6 test schema.
- Đã đối chiếu hash 321 file Java/SQL/YAML/build giữa source và bản kiểm thử, không khác biệt;
  root spotless:check và git diff --check PASS. Không ghi DB local hoặc gọi model thật.
- Các lượt verify trực tiếp trong workspace trước đó bị output IDE/bytecode cũ và thay đổi source trong lúc build;
  không dùng những lượt đó làm bằng chứng PASS. Log kiểm chứng tách riêng ở `.local/dd403-isolated-verify.log`
  và `.local/dd403-trace-verify.log`. Chưa chạy smoke nối ba process Identity/Knowledge/AI Processing thật.

### Ngày 2 – DD-402 và phần analysis của DD-502

Trạng thái: `[x]` Đã triển khai, kiểm thử và bàn giao commit/push ngày 2026-12-06.

- [x] Execute bằng service token, claim job một lần và pin snapshot prompt/model.
- [x] Fake model, structured output đúng kiểu, tối đa một repair, lỗi an toàn và metric.
- [x] Job terminal + result outbox cùng transaction; publisher confirm/mandatory routing và lease fencing.
- [x] Ticket nhận result qua RabbitMQ, dedup/projection/audit nguyên tử; không tự sửa ticket.
- [x] GET analysis cho AGENT/ADMIN cùng tenant; tính stale theo contentVersion, chống event cũ đè bản mới.
- [x] Note đọc source và Postman: [Ngày 2](dd-402-ticket-analysis.md).
- [x] Root `spotless:apply clean verify` thành công: 116 unit/security + 98 integration test, không lỗi/skipped; Worker build thành công nhưng chưa có test/workflow riêng.
- [x] Smoke API ba service và PostgreSQL/RabbitMQ/Redis tạm riêng: login, tạo ticket/job, execute, Rabbit projection, replay một model call và stale sau sửa nội dung đều PASS. Không ghi DB local; container/process thử nghiệm đã dọn.
- [x] Refactor ba class test DD-402 ngày 2026-12-03: Given/When/Then, tên biến rõ nghĩa, tách tình huống gộp, JSON text block, setup/helper cuối file; không đổi production code hoặc thêm class trung gian. Verify hai module liên quan PASS: AI 38 unit/security + 36 IT, Ticket 13 unit/security + 33 IT (120 test, không lỗi/skipped).
- [x] Commit/push theo yêu cầu ngày 2026-12-06.

Ngày 3 đã nối Worker tự nhận yêu cầu analysis explicit, gọi job/execute và tracking request.
Chưa đánh dấu DD-501/502 hoàn tất vì retry/recovery tổng thể và draft còn chưa triển khai.

### DD-401 - Vòng đời AI job

Trạng thái: `[x]` Đã kiểm thử, commit và push `65799ea` ngày 2026-12-02.

- [x] POST/GET internal job, tenant và requestedBy khớp delegation đã ký.
- [x] SHA-256 input chuẩn hóa, replay và unique constraint chống hai request cạnh tranh.
- [x] QUEUED/RUNNING/SUCCEEDED/FAILED, claim một lần, completion idempotent.
- [x] Identity cấp service JWT 5 phút cho Worker có bcrypt credential và tenant allowlist; tắt mặc định.
- [x] Migration AI V001, entity/repository JPA trực tiếp, profile local và contract internal riêng.
- [x] Refactor theo convention đơn giản: bỏ repository port/adapter/entity mapping; giữ API/schema; verify lại 22 unit/security + 15 IT thành công.
- [x] Clean verify toàn monorepo thành công; AI Processing Service cuối cùng 22 unit/security + 15 IT, Identity 10 unit + 18 IT.
- [x] Bàn giao commit theo yêu cầu ngày 2026-12-02.
- [x] Đã push theo yêu cầu, commit `65799ea`.

Ghi chú: [DD-401](dd-401-ai-job-lifecycle.md). Chưa có runner/model/consumer, job mới ở QUEUED.

### DD-304 - Thay thế và xóa phiên bản

Trạng thái: `[x]` Đã kiểm thử, commit/push `8ebe123`.

- [x] POST /documents/{id}/versions nhận file, ADMIN cùng tenant và If-Match bắt buộc.
- [x] Giữ active version cũ khi bản mới QUEUED/PROCESSING/FAILED; chống hai replacement cùng version.
- [x] Activation chuyển pointer, retire bản cũ và ghi knowledge.document.activated.v1 trong cùng transaction.
- [x] DELETE loại khỏi search ngay khi commit; cleanup file/chunk bất đồng bộ, không restore document đã xóa.
- [x] Cleanup có lease/token fencing, retry storage và recovery sau crash, bảo vệ current/active version.
- [x] V006 thêm file_name theo version, SUPERSEDED và các cột cleanup; giữ metadata tombstone.
- [x] Bổ sung activeVersionId/documentStatus, cập nhật OpenAPI, event schema và hướng dẫn Postman.
- [x] Clean verify Knowledge/shared libs pass: 60 unit/security test và 29 integration test PostgreSQL/MinIO thật.
- [x] Commit/push `8ebe123`.

Ghi chú: [DD-304](dd-304-document-lifecycle.md). Workflow prepare/index vẫn chờ nối event ở DD-501;
cleanup có scheduler riêng chạy được không cần RabbitMQ.

### DD-303 - Embedding và vector search

Trạng thái: `[x]` Đã kiểm thử, commit/push `efef3ba`.

- [x] Fake embedding local và HTTP adapter thật, cùng contract vector 1.536 chiều.
- [x] Index theo batch 64, kiểm tra toàn bộ kết quả rồi activate nguyên tử; retry không lưu vector dở dang.
- [x] Hibernate vector/JPA, V005 và truy vấn cosine có tenant/active/model/ACL/tags trong SQL.
- [x] Internal search dùng service JWT riêng, kiểm tra delegation đã ký và scope knowledge:search.
- [x] Fixture Recall@5 và test batch lỗi, vector sai, identity giả mạo, ACL và rollback.
- [x] Clean verify Knowledge/shared libs pass: 56 unit/security test và 19 integration test với PostgreSQL/MinIO thật.
- [x] Recall@5 fixture fake đạt 1.0; kiểm chứng migration V001→V005 và sửa lazy-loading của DD-302.
- [x] Commit/push `efef3ba`.

Ghi chú: [DD-303](dd-303-embedding-search.md). Chưa cấp service token từ Identity; workflow tự động nối ở DD-501.

### DD-302 - Trích xuất và chia chunk

Trạng thái: `[x]` Commit/push `b2ed80c`. Đã kiểm chứng integration test ngày 2026-10-18 và sửa truy vấn lazy-loading trong thay đổi DD-303.

- [x] PDF/DOCX/TXT extractor, giữ trang/heading khi có thông tin và chuẩn hóa Unicode/khoảng trắng.
- [x] Chunker CL100K_BASE mục tiêu 700 token, overlap tối đa 100, trần 1.000; checksum xác định.
- [x] IngestionService nội bộ kiểm tra size/SHA-256, lưu chunk bằng JPA và migration V004.
- [x] Chunk + prepared_at cùng transaction, khóa commit chống trùng; chưa kích hoạt ACTIVE.
- [x] File rỗng/mã hóa/hỏng thất bại an toàn; lỗi storage giữ QUEUED để retry.
- [x] Unit test Knowledge pass 42 test; clean test toàn monorepo pass 67 test ngày 2026-10-10.
- [x] Root verify -DskipITs pass: compiler/Enforcer/formatter/unit test/đóng gói; chưa phải full verify.
- [x] Integration test PostgreSQL/MinIO đã pass cùng DD-303 ngày 2026-10-18; EntityGraph/join fetch tải version trước khi đọc field.
- [x] Commit/push `b2ed80c`.

Ghi chú: [DD-302](dd-302-extraction-chunking.md). Chưa thêm public API; nối event ở DD-501, embedding ở DD-303.

### DD-301 - Luồng upload Knowledge

Trạng thái: `[x]` Commit/push 00e219f; migration V003 đã được kiểm chứng trong clean verify ngày 2026-10-18.

- [x] Metadata/version, JPA Repository và Flyway.
- [x] Một API multipart upload trực tiếp qua Knowledge, không còn signed URL/complete theo quyết định 2026-10-07.
- [x] Xác minh byte thật, MIME/size và tính SHA-256 trước khi lưu MinIO.
- [x] Tenant từ JWT, API quản trị chỉ cho ADMIN.
- [x] V002 bỏ expiry, giữ metadata cũ và ghi ingestion request cùng transaction với document mới.
- [x] Đổi enum sang ALL_TENANT_USERS, SUPPORT_TEAM_ONLY, LIMITED_ACCESS; V003 chuyển dữ liệu cũ và constraint, cập nhật API/test/tài liệu.
- [x] Kiểm chứng V003 và dữ liệu cũ bằng integration test ngày 2026-10-18; clean verify V001→V005 pass.
- [x] OpenAPI, ghi chú triển khai và hướng dẫn Postman.
- [x] `clean verify` Knowledge sau gộp API pass: 16 unit test và 9 integration test, gồm HTTP 413 và migration dữ liệu cũ.
- [x] Hồi quy toàn monorepo đã pass ngày 2026-10-06 trước khi đổi contract; lần này kiểm thử module Knowledge và shared libs liên quan.
- [x] Bàn giao commit DD-301 theo yêu cầu ngày 2026-10-09; `clean test` Knowledge và shared libs pass 16 unit test. Docker chưa hoạt động nên chưa xác minh integration test V003.

Ghi chú: [DD-301](dd-301-knowledge-upload.md). Phần publisher/consumer ingestion được nối ở DD-501; chưa có extraction/search.

## Task vừa hoàn thành

### DD-204 - Transactional outbox

Trạng thái: `[x]` Đã hoàn thành

- [x] Xác nhận event name, routing key và payload version theo `contracts/events.md`.
- [x] Thêm Flyway `V004` cho `outbox_event`.
- [x] Ghi outbox row trong cùng transaction với ticket mutation.
- [x] Publish pending row tới RabbitMQ bên ngoài business transaction.
- [x] Dùng publisher confirm trước khi đánh dấu row đã publish.
- [x] Giữ failed row có thể retry và an toàn qua service restart.
- [x] Test publish failure, retry và kỳ vọng duplicate delivery.
- [x] Cập nhật event documentation và tạo ghi chú triển khai DD-204; không cần đổi REST.
- [x] Chạy `clean verify` cho Ticket Service.
- [x] Commit và push DD-204 (`4259c81`).

Definition of done: broker failure mô phỏng để lại outbox row có thể retry và restart publisher không làm mất event.

## Epic 0 - Repository và hạ tầng

| Trạng thái | Task | Kết quả | Commit |
|---|---|---|---|
| [x] | DD-001 Khởi tạo monorepo | Maven root, năm service, hai thư viện, Java 21 và chất lượng build | `3f6c9fd` |
| [x] | DD-002 Hạ tầng local | PostgreSQL, RabbitMQ, Redis, MinIO, OTel, Prometheus và Grafana | `3f6c9fd` |

Tiến độ: **2/2**

## Epic 1 - Identity

| Trạng thái | Task | Kết quả | Commit |
|---|---|---|---|
| [x] | DD-101 Login và JWT | Login tenant/user, RS256 JWT và JWKS | `964fbb5` |
| [x] | DD-102 Refresh rotation | Token-family rotation, logout và phát hiện reuse | `c03d433` |
| [x] | DD-103 Tích hợp resource server | Xác minh JWT và ánh xạ principal trong resource service | `67783ef` |

Tiến độ: **3/3**

## Epic 2 - Ticket core

| Trạng thái | Task | Kết quả | Commit |
|---|---|---|---|
| [x] | DD-201 Ticket CRUD/query | CRUD an toàn theo tenant, phân quyền, filter và lifecycle | `4486560` |
| [x] | DD-202 Optimistic locking/idempotency | ETag/If-Match và Idempotency-Key | `ad0cbc6` |
| [x] | DD-203 Comment và audit | Public/internal comment và append-only audit | `81b8e3f` |
| [x] | DD-204 Transactional outbox | Publish RabbitMQ đáng tin cậy | `4259c81` |

Tiến độ: **4/4**

## Epic 3 - Knowledge

| Trạng thái | Task | Kết quả dự kiến | Commit |
|---|---|---|---|
| [x] | DD-301 Luồng upload | Multipart/MinIO/outbox; IT V003 đã pass | 00e219f |
| [x] | DD-302 Trích xuất và chia chunk | Extractor/chunker/JPA; IT đã pass cùng bản sửa lazy-loading ở DD-303 | b2ed80c |
| [x] | DD-303 Embedding và vector search | Fake/HTTP embedding, pgvector/ACL/service JWT; clean verify pass | efef3ba |
| [x] | DD-304 Thay thế/xóa phiên bản | Replacement/delete, activation outbox và cleanup lease/retry; clean verify pass | 8ebe123 |

Tiến độ: **4/4**

## Epic 4 - AI processing

| Trạng thái | Task | Kết quả dự kiến | Commit |
|---|---|---|---|
| [x] | DD-401 Vòng đời AI job | Job idempotent, input hash, state machine và service credential | `65799ea` |
| [x] | DD-402 Phân tích ticket | Ngày 2 đã verify: prompt snapshot, fake model, schema/repair và result outbox | Bàn giao 2026-12-06 |
| [x] | DD-403 Bản nháp dựa trên tri thức | Pipeline internal, retrieval/ACL/citation; 297 test PASS | Bàn giao 2026-12-27 |
| [x] | DD-404 Khả năng phục hồi/chi phí provider | Timeout/retry/circuit, token/cost và ngân sách; root 327 test PASS | Bàn giao 2026-12-28 |

Tiến độ: **4/4**

## Epic 5 - Worker và projection

| Trạng thái | Task | Kết quả dự kiến | Commit |
|---|---|---|---|
| [~] | DD-501 Event consumer/retry/DLQ | Ngày 3 có Worker analysis explicit và delayed retry/DLQ; draft/knowledge/recovery còn thiếu | Đã bàn giao phần Ngày 3 |
| [~] | DD-502 Ticket AI projection | Analysis và request tracking đã có; draft và trạng thái vận hành đầy đủ còn thiếu | Đã bàn giao phần Ngày 3 |
| [ ] | DD-503 Phê duyệt draft/feedback | Comment được con người duyệt và feedback event | - |

Tiến độ: **0/3**

## Epic 6 - Chất lượng và vận hành

| Trạng thái | Task | Kết quả dự kiến | Commit |
|---|---|---|---|
| [ ] | DD-601 Khả năng quan sát | Trace xuyên service, metric, dashboard và alert | - |
| [ ] | DD-602 Tăng cường bảo mật | Rate limit, scanning, PII control và threat fixture | - |
| [ ] | DD-603 Đánh giá/hiệu năng | Quality dataset, load test và release gate đã đo | - |
| [ ] | DD-604 Demo/tài liệu | Seed data và demo end-to-end tái hiện được | - |

Tiến độ: **0/4**

## Thứ tự bàn giao dự kiến

```text
DD-301 -> DD-302 -> DD-303 -> DD-304
  -> DD-401 -> DD-402 -> DD-403 -> DD-404
  -> DD-501 -> DD-502 -> DD-503
  -> DD-601 -> DD-602 -> DD-603 -> DD-604
```

## Hạng mục thiết kế chưa có mã DD

Các hạng mục này có trong thiết kế nhưng chưa là task riêng trong `backlog.md`. Cần lên lịch rõ ràng thay vì âm thầm thêm vào DD khác.

| Trạng thái | Hạng mục | Thời điểm đề xuất |
|---|---|---|
| [ ] | Upload/download attachment của ticket qua MinIO | Sau khi pattern upload của Knowledge ổn định |
| [ ] | Xác minh assignee là agent active cùng tenant | Sau khi có contract Identity user-directory |
| [ ] | Web UI cho người dùng cuối | Epic frontend riêng sau khi backend API ổn định |

## Quy tắc cập nhật

Khi bắt đầu task:

1. Đổi trạng thái thành `[~]`.
2. Đưa task vào phần **Task hiện tại** cùng checklist triển khai.

Khi hoàn tất task:

1. Xác nhận acceptance test thành công.
2. Thêm hoặc cập nhật implementation note.
3. Commit và push code.
4. Đổi trạng thái thành `[x]`, thêm commit hash và cập nhật tổng tiến độ.

Chỉ dùng `[!]` khi không thể tiếp tục nếu thiếu quyết định hoặc external dependency, đồng thời ghi lý do chặn ngay cạnh task.


promt giải thích source: 
hãy dựa theo design và đưa ra những đoạn source tương ứng, tôi sẽ đọc theo
