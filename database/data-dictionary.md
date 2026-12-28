# Từ điển dữ liệu và quyền sở hữu

## 1. Quy tắc chung

- UUID được sinh phía application bằng UUIDv7 khi được hỗ trợ; UUIDv4 vẫn được chấp nhận.
- Mọi timestamp dùng `timestamptz` UTC.
- Bảng entity có thể sửa bởi người dùng phải có optimistic-lock `version`.
- Bảng thuộc tenant bắt buộc có `tenant_id` dù có thể suy ra, để hỗ trợ indexed predicate an toàn.
- Foreign key không đi xuyên database của service. ID từ service khác chỉ là tham chiếu được xác minh
  bằng claim/API/event.
- JSONB chỉ dùng cho immutable snapshot hoặc metadata linh hoạt, không dùng cho core state cần search.

## 2. Identity database

| Bảng | Mục đích | Field nhạy cảm | Xóa dữ liệu |
|---|---|---|---|
| `tenant` | Vòng đời tenant | không | suspend trước khi xóa |
| `app_user` | Danh tính đăng nhập | email, password hash | ẩn danh hoặc lưu theo policy |
| `user_role` | Role của user trong tenant | không | cascade cùng user |
| `refresh_session` | Rotation/revocation | token hash, IP/agent nếu bổ sung | dọn sau thời hạn + 30 ngày |

## 3. Ticket database

| Bảng | Mục đích | Kiểu cập nhật |
|---|---|---|
| `ticket` | Aggregate root của ticket | optimistic locking |
| `ticket_comment` | Hội thoại append-only | không sửa; đính chính bằng entry mới |
| `ticket_attachment` | Object metadata/status | lifecycle transition |
| `ticket_ai_analysis` | Bản chiếu kết quả AI | upsert một lần theo job |
| `ticket_analysis_request` | Theo dõi yêu cầu analysis trước khi có kết quả | unique tenant/ticket/requested_by/input_content_version, job_id dùng làm event identity |
| `ticket_ai_draft` | Bản chiếu draft/phê duyệt | kết quả bất biến, chỉ sửa approval metadata |
| `ticket_audit` | Audit trail append-only | chỉ insert |
| `idempotency_record` | Chống command replay | dọn theo TTL |
| `outbox_event` | Phát event tin cậy | đánh dấu published |
| `processed_event` | Consumer deduplication | TTL >= cửa sổ replay của nguồn |

## 4. AI database

Ngày 2 bổ sung Flyway AI V002 và Ticket V005. `ai.prompt_template` có ACTIVE theo tenant hoặc mặc định;
prompt đã publish không được sửa nội dung/xóa. `ai.ai_job` pin prompt version/checksum/model và full template/schema,
ghi model_call_count (0–2) cùng model_latency_ms. DD-404 bổ sung token/cost chi tiết bên dưới.
`ai.outbox_event` giữ result chờ gửi với lease_token/lease_until, attempt_count và publisher confirmation.

`ticket.ticket_ai_analysis` dùng job_id làm khóa duy nhất (không thêm ID trung gian), giữ input_content_version,
output hoặc error_code và payload_hash để phát hiện completion khác nhau cho cùng job. `stale` không lưu cứng:
tính lúc đọc theo contentVersion ticket, tránh bị sai sau khi ticket đổi. Failure chưa xác định được version lưu NULL.
`ticket.processed_event` dedup consumer/event_id; projection/dedup/audit commit cùng nhau. Audit actor NULL chỉ hệ thống.
Không có foreign key xuyên database từ Ticket tới AI job. Schema thực thi lấy từ Flyway, không chạy file DDL tham chiếu
thay cho migration. TTL tự dọn processed_event và retention input chưa triển khai trong ngày 2.

DD-401 dùng Flyway `V001__ai_jobs.sql` để tạo `ai.ai_job`. Job lưu snapshot input, SHA-256, requested_by,
correlation_id, trạng thái QUEUED/RUNNING/SUCCEEDED/FAILED và thời điểm bắt đầu/kết thúc.
Unique `(tenant_id, job_type, subject_id, input_hash)` chống tạo lại logical job; input_hash gồm operation,
subject và người được đại diện, không gồm correlation ID. Constraint kiểm tra trạng thái/timestamp/output/error
nhất quán. Claim/complete khóa dòng theo tenant.

`ai_job.input_payload` có thể chứa nội dung ticket và là dữ liệu nhạy cảm. Áp dụng retention 30 ngày
hoặc che dữ liệu sau khi kết thúc, nhưng giữ hash/metric. `prompt_template` là dữ liệu audit cấu hình,
không được hard-delete sau khi dùng. `model_usage` không chứa raw prompt/output.

### DD-404: usage và ngân sách AI

DD-404 (AI migration V004): `ai.model_usage` là sổ ghi **mỗi lần thử gọi provider**,
gồm tenant/job, request_id (job:initial hoặc job:repair), attempt_number, provider/model,
token vào/ra/cache, thời gian, trạng thái và tiền giữ chỗ/tính phí theo micro-USD (1 USD = 1.000.000 micro-USD).
Không lưu prompt, output, API key hoặc lỗi gốc của provider trong bảng này.
`ai.daily_model_budget` cộng tiền đã tiêu và đang giữ chỗ theo tenant/ngày UTC. PostgreSQL cập nhật
có điều kiện trong transaction ngắn để hai job không tiêu quá hạn mức; Redis chỉ phản chiếu có version.
Timeout/kết quả không xác định giữ mức phí tối đa đã đặt chỗ, không giả định provider chưa tính tiền.
Record RESERVED bỏ dở khi process chết **không tự hoàn tiền**. Cần đối soát provider trước khi xử lý vận hành;
khôi phục job RUNNING thuộc DD-501, không coi task này đã giải quyết recovery.
`ai_job.provider_attempt_count` khác `model_call_count`: retry kết nối tăng physical attempt,
không tăng số lượt schema (tối đa initial + một repair). Token/cost tổng hợp từ ledger lúc job kết thúc.
`usage_estimated=true` nếu dùng fake hoặc có kết quả chưa biết; `estimated_cost_usd` không phải hóa đơn thật.
`model_latency_ms` chỉ cộng thời gian các provider attempt, không cộng retrieval Knowledge.

## 5. Knowledge database

DD-301 dùng Flyway V001, V002__single_request_upload.sql và V003__rename_document_access_scopes.sql cho `knowledge_document`, `document_version`, `outbox_event`.
Document giữ `current_version_id`; `active_version_id` vẫn NULL đến khi ingestion kích hoạt.
`file_name` lấy từ multipart filename đã loại đường dẫn; MIME/size/SHA-256 được xác minh/tính từ byte thật.
V002 bỏ upload_expires_at và chuyển reservation UPLOADING cũ sang FAILED/UPLOAD_FLOW_REPLACED, không xóa metadata.
V003 đổi giá trị visibility sang ALL_TENANT_USERS, SUPPORT_TEAM_ONLY, LIMITED_ACCESS và chuyển dữ liệu cũ tương ứng; giữ nguyên tên cột/field visibility.
Upload mới lưu trực tiếp key `documents/` và trạng thái QUEUED. SHA-256 chỉ có thể NULL ở dữ liệu lịch sử chưa được nhận.

`knowledge_document` là danh tính ổn định. `document_version` biểu diễn mỗi lần ingest/version.
`document_chunk` thuộc đúng một immutable version. Chỉ chunk thuộc `active_version_id` của document
được search.

Vector dimension bị ràng buộc bởi schema. Không âm thầm chèn embedding từ model có dimension khác.

DD-302 thêm Flyway V004__document_chunks.sql: document_version có chunking_version và prepared_at;
document_chunk lưu ordinal từ 0, page_number nullable, heading, content, content_checksum SHA-256,
token_count và created_at. UNIQUE(version, ordinal) chống chunk trùng; hai composite FK bảo đảm chunk
thuộc đúng document/version/tenant. Chưa thêm embedding hoặc search_vector vào migration DD-302.
prepared_at chỉ được ghi cùng transaction lưu đủ chunk. Trạng thái sau chuẩn bị là PROCESSING,
active_version_id không đổi; chưa được search trước bước embedding/kích hoạt của DD-303/DD-304.

DD-303 thêm V005__embedding_search.sql: document_chunk.embedding là vector(1536), NULL trong staging.
document_version lưu embedding_model, embedding_dimension=1536 và activated_at.
Chỉ activate khi toàn bộ chunk có vector hợp lệ; active_version_id và các vector commit cùng transaction.
document_acl cấp quyền USER/ROLE cho LIMITED_ACCESS; ADMIN vẫn cần ACL khi tìm restricted document.
Search dùng exact cosine sau khi lọc tenant/active/model/ACL/tags, chưa thêm ANN/full-text index.

DD-304 thêm V006: file_name theo version, trạng thái SUPERSEDED và các field cleanup_after,
cleanup_token, cleanup_lease_until, cleanup_attempts, cleanup_error_code, cleaned_at.
SUPERSEDED chỉ phiên bản bị thay thế; current/active pointer không được cleanup khi document chưa xóa.
Xóa document giữ row tombstone, xóa file/chunk/vector bất đồng bộ và loại bỏ ACL. Unique index outbox
giới hạn một knowledge.document.activated.v1 cho mỗi documentVersionId.

## 6. Chiến lược migration

- Mỗi service sở hữu `V001__baseline.sql`, các forward migration sau đó và Flyway history.
- Không bao giờ sửa migration đã được áp dụng.
- Thay đổi phá hủy dùng chiến lược expand-migrate-contract qua nhiều release.
- Index lớn dùng thao tác online/concurrent khi database hỗ trợ.
- Chỉ seed reference value; user test/demo thuộc script của local profile.
