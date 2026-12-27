# DD-403 – Gợi ý trả lời dựa trên tài liệu

## 1. Phạm vi

DD-402 trả lời câu hỏi “ticket nói về vấn đề gì?”. DD-403 tạo **câu trả lời nháp có nguồn tài liệu**.
Không tự gửi cho khách hàng và không tự sửa ticket.
Chỉ delegation có role AGENT/ADMIN đã ký mới được tạo, xem hoặc chạy draft; roles trong input không có quyền hạn.

Luồng hiện tại:

```text
POST internal job (DRAFT_REPLY) -> POST execute
 -> claim QUEUED -> RUNNING, lưu snapshot prompt/model, commit
 -> Identity cấp token Knowledge cho AI Processing
 -> Knowledge search theo tenant/user/roles đã xác minh
 -> model tạo bản nháp -> backend kiểm tra schema + citation
 -> lưu SUCCEEDED/FAILED và result outbox trong cùng transaction
```

DD-403 triển khai pipeline internal và event kết quả. **Chưa nối API draft của Ticket, Worker draft consumer,
Ticket projection hay nút phê duyệt**; đó là phần draft của DD-501/502/503. Publisher hiện có có thể gửi
`ai.draft.completed.v1`/`ai.draft.failed.v1`; khi chưa có queue nhận, mandatory routing giữ event để retry.
Không đánh dấu event đã giao nếu chưa có consumer.

## 2. Đọc source theo thứ tự

1. `AiJobInternalController.execute`: đọc loại job, chuyển DRAFT_REPLY sang `DraftReplyService`.
2. `DraftReplyService.execute`: luồng tổng thể, hai transaction ngắn và network I/O ở giữa.
3. `claim`: khóa job, kiểm tra tenant/user/type, dùng prompt tenant hoặc prompt mặc định.
4. `draftInput` và `retrievalQuery`: chỉ lấy field được phép; query gồm subject, description và comment khách gần nhất.
5. `KnowledgeRestClient.search`: lấy service token từ Identity, sau đó gọi Knowledge. Không lấy ACL từ input.
6. `generateDraft`: lấy tối đa 8 nguồn có score >= 0.2; chỉ đưa tối đa 1500 ký tự mỗi đoạn vào prompt.
7. `validateOutput`: citation phải đúng cả chunkId và documentId; label/excerpt lấy từ Knowledge, không lấy từ model.
8. `finish`: lưu output hoặc mã lỗi an toàn và outbox nguyên tử.
9. `DraftReplyIT`: đọc case cơ bản trước, sau đó repair, lỗi dependency, replay và concurrency/rollback.

Ngưỡng 0.2 là guard ban đầu, **không phải xác suất chính xác hoặc bằng chứng chất lượng RAG đã đo**.
Cần hiệu chỉnh với dataset/model thật ở DD-603. Citation hợp lệ chứng minh nguồn có trong retrieval,
không chứng minh mọi câu trả lời đều đúng: nhân viên vẫn phải kiểm tra nội dung.

## 3. Cấu hình local

Identity cần thêm client riêng, tắt mặc định:

```text
PROCESSING_CLIENT_ENABLED=true
PROCESSING_CLIENT_PASSWORD_HASH=<bcrypt của secret AI Processing>
PROCESSING_CLIENT_TENANT_IDS=<tenant UUID được phép>
```

AI Processing:

```text
PROCESSING_CLIENT_SECRET=<secret khớp bcrypt bên Identity>
IDENTITY_URL=http://localhost:8081
KNOWLEDGE_BASE_URL=http://localhost:8084
```

Không commit secret. Dùng TLS ngoài localhost. Credential Worker giữ nguyên, không dùng lại cho Processing.
Nếu chạy bằng IDE, điền biến vào Environment variables của Run Configuration đúng service rồi restart.
`.env.example` là mẫu tham khảo, ứng dụng chạy từ IDE không tự đọc file này.
Identity quyết định subject/audience/scope theo HTTP Basic client, caller không được tự chọn:

| Client | Subject | Audience | Scope |
|---|---|---|---|
| Worker | ai-worker | ai-internal | ai:jobs |
| AI Processing | ai-processing-service | knowledge-internal | knowledge:search |

Cả hai token sống 5 phút, dùng user/tenant active và role hiện tại từ DB. Response service token có thêm `roles`
để Processing gửi request khớp signed delegation. Knowledge vẫn xác minh JWT và ACL trong SQL.
Thiếu credential hoặc Knowledge lỗi: job FAILED/AI_KNOWLEDGE_UNAVAILABLE, không fake kết quả retrieval.

Khởi động lại AI Processing để Flyway chạy `V003__draft_reply_prompt.sql`. Chưa có provider LLM thật trong task này;
fake model tạo demo từ đoạn trích, không phải suy luận AI thật. Fake không bảo đảm thực hiện tone/locale;
fallback NO_KNOWLEDGE hỗ trợ en/vi. Timeout/circuit breaker/budget/PII control đầy đủ còn ở DD-404/602.

## 4. Postman – copy URL và body

Chuẩn bị Identity, Knowledge (tài liệu đã active/index), AI Processing.

### Lấy token gọi AI Processing

`POST http://localhost:8081/internal/v1/service-tokens`

Authorization: Basic Auth, username `ai-worker`, password là secret Worker đã cấu hình.
Body raw JSON (đổi UUID theo dữ liệu của bạn):

```json
{
  "tenantId": "00000000-0000-4000-8000-000000000001",
  "requestedBy": "00000000-0000-4000-8000-000000000102"
}
```

Copy accessToken. Không dùng token đăng nhập người dùng hay token Knowledge cho API AI jobs.

### Tạo job nháp

`POST http://localhost:8083/internal/v1/ai-jobs`

Authorization: Bearer Token vừa lấy; Content-Type: application/json.

```json
{
  "jobId": "43000000-0000-4000-8000-000000000001",
  "tenantId": "00000000-0000-4000-8000-000000000001",
  "jobType": "DRAFT_REPLY",
  "subjectType": "TICKET",
  "subjectId": "20000000-0000-4000-8000-000000000001",
  "requestedBy": "00000000-0000-4000-8000-000000000102",
  "correlationId": "draft-demo-1",
  "input": {
    "subject": "Cannot sign in",
    "description": "Password reset fails",
    "contentVersion": 0,
    "locale": "en",
    "tone": "PROFESSIONAL",
    "latestComments": [
      {"authorType": "CUSTOMER", "body": "The reset link expired"}
    ]
  }
}
```

`subjectId`/contentVersion/input phải là snapshot ticket thật. Endpoint internal tin cậy Worker, không tự đọc DB Ticket.
Comment sắp xếp cũ đến mới. Khi đổi nội dung, dùng jobId mới. Input giống hệt có thể trả canonical jobId đã có:
luôn lấy `jobId` từ response.

### Chạy job

`POST http://localhost:8083/internal/v1/ai-jobs/<jobId từ response>/execute`

Cùng Bearer Token, **không cần body**. `200` có thể là SUCCEEDED hoặc FAILED: kiểm tra trường `status`.
`202` nghĩa job đang RUNNING, không phải đã có kết quả.

Kết quả nằm trong `output`: reply, citations, needsHumanReview=true, riskFlags.
Không có nguồn phù hợp: citations rỗng, riskFlags chứa NO_KNOWLEDGE, modelCallCount=0.

`GET http://localhost:8083/internal/v1/ai-jobs/<jobId>` xem lại kết quả với cùng tenant/user.
Chạy lại job terminal trả kết quả cũ, không gọi model thêm. FAILED là terminal, không tự restart.

## 5. Giới hạn cố ý giữ nguyên

- Tối đa một repair sau JSON/citation sai; provider lỗi không gọi repair.
- Schema từ chối field lạ, key trùng, trailing JSON, citation trùng/sai và output quá dài.
- Model không được tự chọn nguồn hoặc ACL; context được backend tạo và đánh dấu dữ liệu không đáng tin.
- Label chuẩn và excerpt tối đa 300 ký tự trong kết quả; không trả toàn bộ chunk.
- Job và outbox nguyên tử; process chết lúc RUNNING vẫn cần recovery/reconciliation ở DD-404/501.
- `modelLatencyMs` hiện tính cả bước retrieval trong pipeline draft; DD-404 cần tách usage/độ trễ provider trước khi dùng cho SLO hoặc chi phí provider.
- Tài liệu có thể đổi quyền/bị xóa sau thời điểm retrieval: đây là snapshot, chưa có revalidation lúc phê duyệt.
- Không thay đổi các migration cũ hoặc ghi dữ liệu vào DB local khi chạy test container.

## 6. Kiểm thử

Chạy offline nếu dependency và Docker image đã có:

```powershell
.\mvnw.cmd -B -o -pl services/identity-service,services/ai-processing-service -am spotless:apply verify
```

`DraftReplyIT`: grounded output, NO_KNOWLEDGE, nguồn yếu, citation bịa/sai document, repair tối đa một lần,
dependency failure, replay, isolation tenant/user, ACL không lấy từ input, network ngoài transaction,
concurrent claim và rollback outbox. `KnowledgeRestClientTest`: HTTP delegation thật tới stub local,
roles do Identity trả, correlation/W3C trace context, response limit, lỗi auth và thiếu credential. `IdentityLoginIT`: JWT ký thật cho
Processing, scope/audience riêng, allowlist và người dùng disabled. Các test analysis cũ chạy hồi quy.

Kết quả ngày 2026-12-25: root offline clean verify trên bản sao source riêng PASS; verify lại module AI
sau bổ sung chuyển tiếp trace context cũng PASS. Tổng báo cáo cuối: **297 test, 0 failure/error/skipped**
(Identity 11 unit + 20 IT, Ticket 14 + 44, AI Processing 51 + 55, Knowledge 60 + 29, Worker 4 + 9).
Đã đối chiếu hash 321 file runtime/build với workspace, không khác biệt; root spotless:check và git diff --check PASS.
Các lượt chạy trực tiếp trong workspace gặp output bytecode cũ/IDE nên không được dùng làm kết quả kiểm chứng.
Không chạy smoke nối ba process thật; các boundary được kiểm thử riêng bằng PostgreSQL/RabbitMQ/Redis/MinIO container,
HTTP stub local và JWT ký thật. Bàn giao commit/push theo yêu cầu ngày 2026-12-27.

Hai thư mục kiểm thử tạm còn giữ vì môi trường chặn lệnh dọn: `E:\dd403-03ea7c34`
và `.local/dd403-verification-153c96bc0dbf4540a242bd4f0d90bf19` (bản sao ban đầu chưa đầy đủ do giới hạn độ dài path).
Không phải source gốc; các log kiểm chứng ở `.local/dd403-*.log` được giữ để đối chiếu.
