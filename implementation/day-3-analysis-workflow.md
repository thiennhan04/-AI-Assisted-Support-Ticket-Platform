# Ngày 3 – Tự động chạy phân tích ticket

## Mục đích

Không phải tự gọi API tạo job và execute nữa. Nhân viên chỉ yêu cầu phân tích ticket:

```text
POST /v1/tickets/{id}/ai-analysis
→ Ticket lưu request + snapshot event + audit trong một transaction
→ TicketOutboxPublisher gửi ticket.analysis.requested.v1
→ Queue ai.ticket-analysis.q
→ AnalysisRequestConsumer nhận yêu cầu
→ AnalysisJobClient lấy service token, tạo job DD-401 và execute DD-402
→ AiResultPublisher gửi kết quả
→ TicketAnalysisConsumer lưu kết quả
→ GET /v1/tickets/{id}/ai-analysis
```

Đây là phần analysis của DD-501/502, không phải toàn bộ hai task. Không tự phân tích mọi ticket mới tạo;
`ticket.created.v1` chưa được bind vào Worker trong đợt này. Draft và knowledge ingestion là luồng riêng.

## Thứ tự đọc source

1. `TicketController.requestAnalysis`: cửa nhận yêu cầu HTTP, không cần body.
2. `TicketAnalysisService.requestAnalysis`: kiểm tra AGENT/ADMIN cùng tenant, khóa ticket, tìm request cũ,
   lưu request/outbox/audit. Cùng tenant/ticket/người yêu cầu/contentVersion dùng lại job cũ.
3. `JpaTicketOutboxAdapter.appendAnalysisRequested`: event chứa đúng subject/description/version lúc yêu cầu.
   Worker không đọc lại nội dung ticket mới hơn. Event ID và job ID là cùng một UUID.
4. `AnalysisRequestConsumer.receive`: kiểm tra envelope, gọi HTTP client; chỉ ACK khi job terminal.
5. `AnalysisJobClient.execute`: ba bước tách rõ trong comment: lấy token → tạo job → execute.
6. `AnalysisService.execute`: luồng DD-402 đã có, không viết lại.
7. `AiResultPublisher` và `TicketAnalysisConsumer`: đường trả kết quả đã có.

Worker chỉ thêm hai class production, không thêm service/port/adapter/mapper trùng trách nhiệm.
Ticket thêm một entity request và một Spring Data repository, tái sử dụng service và outbox hiện có.
Migration mới là `V006__ticket_analysis_requests.sql`, không sửa các migration cũ đã chạy.

## Trạng thái và chống trùng

- Request và kết quả là hai bản ghi khác nhau: request có trước khi Worker chạy; result chỉ có sau khi kết thúc.
- GET trả `QUEUED` khi request mới nhất chưa nhận kết quả; không suy diễn đây là trạng thái RUNNING thời gian thực.
- Khi nhận kết quả, GET trả SUCCEEDED/FAILED như DD-402. Không sửa category/priority hay version của ticket.
- Sửa nội dung làm contentVersion tăng; yêu cầu tiếp theo tạo job mới và kết quả cũ vẫn được giữ.
- Cùng nội dung và người yêu cầu trả lại cùng job, kể cả khi job đã FAILED. Chưa có lệnh reset terminal job.
- Input gửi AI Processing Service có thêm `requestId` bằng job ID. Nó tách yêu cầu mới khỏi các job tạo thủ công trước đó
  có cùng nội dung; snapshot này ổn định khi retry. Parser phân tích chỉ lấy ba field nội dung đã cho phép.
- Request API từ chối snapshot vượt giới hạn byte trước khi ghi outbox, không để Worker thử vô ích.

## Retry và DLQ

- Lần gửi đầu + bốn lần retry sau 10 giây, 1 phút, 5 phút, 30 phút.
- HTTP 408/429/5xx, mất kết nối/timeout, job còn RUNNING: retry cùng event/job ID.
- Event sai hoặc HTTP 4xx khác: đưa thẳng vào `ai.ticket-analysis.dlq`.
- Job terminal FAILED đã được xử lý: ACK; lỗi nghiệp vụ đi qua result outbox của AI Processing Service, không tạo job mới.
- Message gửi sang retry/DLQ có publisher confirm + mandatory routing rồi mới ACK message gốc.
  Khi broker hand-off lỗi, NACK/requeue message gốc. Crash có thể tạo delivery trùng; service job xử lý idempotent.
- Request, retry và DLQ dùng quorum queue. Retry queue bật dead-letter at-least-once và overflow reject-publish
  để giữ message khi route trả về queue chính chưa sẵn sàng. Không tự xóa hay đổi loại queue có sẵn trên broker.
- Header `attempt`, `lastErrorCode` được cập nhật; payload/event ID/correlation ID và traceparent hợp lệ được giữ.
- Không log token, credential, subject/description hoặc response lỗi của provider.
- Redis lease chưa thêm: đây chỉ là tối ưu theo design, không phải bảo đảm chống trùng. DB claim của DD-402
  mới là ranh giới chính xác. Không giữ transaction DB trong lúc gọi HTTP/model.

Giới hạn còn lại: reconciliation mỗi 15 phút, phục hồi job RUNNING sau crash, retry lại model cho terminal FAILED,
failure notification riêng cho lỗi vận hành Worker, rate limit và các pool draft/knowledge chưa triển khai.
Request mắc DLQ vẫn hiện QUEUED (chờ kết quả), chưa có màn hình trạng thái vận hành. Khắc phục nguyên nhân rồi
replay nguyên message từ DLQ, không tạo ID mới. DD-501/502 vẫn để trạng thái đang triển khai.

## Chạy local

Chạy PostgreSQL, Redis, RabbitMQ và Identity/Ticket/AI Processing Service như DD-402. Identity local cần seed user.
Worker là ứng dụng không có HTTP server, không cần DB riêng.

Identity cần cấu hình:

```text
SERVICE_CLIENT_ENABLED=true
WORKER_CLIENT_PASSWORD_HASH=<bcrypt hash của secret Worker>
WORKER_CLIENT_TENANT_IDS=00000000-0000-4000-8000-000000000001
```

Worker cần cấu hình:

```text
WORKER_ANALYSIS_ENABLED=true
WORKER_CLIENT_SECRET=<secret plaintext tương ứng bcrypt bên Identity>
IDENTITY_URL=http://localhost:8081
AI_PROCESSING_URL=http://localhost:8083
RABBITMQ_HOST=localhost
RABBITMQ_PORT=5672
RABBITMQ_USERNAME=platform
RABBITMQ_PASSWORD=<password RabbitMQ local>
```

Không commit secret thực. Ngoài localhost phải dùng TLS và giới hạn network/ACL broker: Worker là backend
được tin cậy để delegation, không nhận message trực tiếp từ browser hay người dùng cuối.

Ticket: bật `OUTBOX_PUBLISHER_ENABLED=true`, `AI_ANALYSIS_CONSUMER_ENABLED=true`.
AI Processing Service: bật `AI_RESULTS_ENABLED=true`; hiện model vẫn là fake.
Khởi động Worker trước khi test; các event cũ chưa có route vẫn được Ticket outbox giữ để retry.

Prefetch 10, concurrency 2, connect timeout 3 giây, read timeout mặc định 60 giây,
shutdown timeout 60 giây. Giá trị retry-delay-multiplier chỉ dùng rút ngắn thời gian trong test,
không thay đổi trên broker đã có queue TTL khác.

## Postman – chỉ cần user token AGENT/ADMIN

```http
POST http://localhost:8082/v1/tickets/<ticketId>/ai-analysis
Authorization: Bearer <accessToken đăng nhập agent/admin>
```

Không cần body hoặc service token. Response 202 có `jobId`, `status`, `inputContentVersion`, `requestedAt`.
Gửi lại cùng request kiểm tra jobId không đổi.

```http
GET http://localhost:8082/v1/tickets/<ticketId>/ai-analysis
Authorization: Bearer <accessToken đăng nhập agent/admin>
```

Ban đầu QUEUED; sau đó SUCCEEDED có summary/category/priority/rationale. Nếu Worker chưa chạy hoặc bị lỗi,
không tự kết luận QUEUED là phân tích đã thành công. Xem log mã lỗi an toàn và queue/DLQ RabbitMQ.

## Đọc test

- `TicketAnalysisIT.agentRequestsAnalysisAndSeesQueuedJob`: API và trạng thái ban đầu.
- `repeatingRequestReusesJobAndOutboxEvent`: không ghi trùng request/event/audit.
- `queuedEventKeepsOriginalContentSnapshot`: không phân tích nhầm phiên bản mới hơn.
- `failedAuditRollsBackAnalysisRequestAndOutbox`: transaction atomic.
- `AnalysisRequestWorkflowIT.queuedRequestCreatesAndExecutesJob`: broker thật, HTTP thật tới stub Identity/AI Processing Service.
- Các test tiếp theo tách riêng duplicate, HTTP 503, RUNNING, HTTP 401, retry hết lượt, JSON sai và sai định danh.

HTTP stub không thay thế kiểm thử business DD-401/402 đã có trong AI Processing Service; không gọi LLM thật hoặc dùng tiền API.

Kiểm thử ngày 2026-12-06: Ticket 14 unit/security + 42 IT, AI Processing Service 38 unit/security + 36 IT,
Worker 4 unit + 9 IT; tổng 143 test PASS, không lỗi/skipped. Worker unit test còn kiểm tra ACK sau confirm,
broker publish lỗi và broker NACK đều không làm mất message gốc.

Smoke test bốn JAR thật trên PostgreSQL/RabbitMQ/Redis tạm riêng PASS: chỉ gọi API request, Worker tự lấy
service token/tạo job/execute và kết quả về Ticket. Gọi lại cùng nội dung chỉ có một model call; sửa nội dung
tạo job mới và đánh dấu bản cũ stale; priority gốc không đổi. Không dùng DB local, không gọi model trả phí.
Smoke phát hiện và đã sửa constructor injection của TicketOutboxPublisher khi bật outbox thật;
`RabbitOutboxSenderAdapterTest.springCreatesEnabledOutboxPublisher` giữ kiểm thử hồi quy cho lỗi đó.
