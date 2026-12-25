# Ngày 2 – Phân tích ticket và nhận gợi ý

Phạm vi: DD-402 và phần **analysis** của DD-502, kèm đường truyền kết quả RabbitMQ.
Đây là phạm vi ngày 2, chưa phải toàn bộ DD-501/502. Ngày 3 đã có Worker tự nhận yêu cầu analysis explicit
và request tracking: xem [luồng tự động](day-3-analysis-workflow.md). Draft, reconciliation/recovery và tracking
RUNNING thời gian thực vẫn chưa triển khai.

## Chức năng này giúp gì?

Nhân viên mở ticket và nhận gợi ý tóm tắt, category, priority và lý do. AI không tự sửa ticket.
Ví dụ ticket “Cannot sign in” có thể nhận category ACCOUNT; nhân viên vẫn là người quyết định.
Model hiện tại là fake theo từ khóa tiếng Anh để chạy local, **không phải AI thật**.

Luồng hôm nay:

```text
Tạo job → gọi execute bằng service token → chọn và lưu snapshot prompt
→ fake model → kiểm tra JSON (sai thì sửa đúng một lần)
→ lưu kết quả job + outbox cùng transaction
→ RabbitMQ → Ticket lưu gợi ý + chống nhận trùng + audit
→ nhân viên GET /v1/tickets/{id}/ai-analysis
```

## Thứ tự đọc source cho người mới

1. Bắt đầu từ ba test đơn giản được chỉ rõ ở mục **Đọc test theo từng tình huống** bên dưới.
2. `AiJobInternalController.execute`: chỉ nhận ID, không cho client gửi kết quả hoặc tự đổi trạng thái.
3. `AnalysisService.execute`: claim job, gọi model, kiểm tra kết quả, kết thúc job.
4. `AnalysisService.claim`: khóa job; chỉ QUEUED được chạy; chọn prompt tenant trước, mặc định sau.
5. `FakeLanguageModelAdapter.generate`: input là subject/description; output là chuỗi JSON bốn field.
6. `TicketAnalysisResult.parse`: chuyển JSON hợp lệ thành record có kiểu; không chấp nhận field thừa/sai kiểu.
7. `AnalysisService.finish`: SUCCEEDED/FAILED và event chờ gửi được commit cùng nhau.
8. `AiResultPublisher.publishNext`: lấy một event, gửi ngoài transaction, đợi broker xác nhận rồi đánh dấu.
9. `TicketAnalysisConsumer.receive` → `TicketAnalysisService.receiveCompleted/receiveFailed`: xác minh payload, chống trùng và lưu gợi ý.
10. `TicketAnalysisService.get`: kiểm tra quyền nhân viên và tính stale theo contentVersion hiện tại.

Không tạo Command sao chép request, repository port/adapter trung gian, hay mapper class chỉ cho một phép chuyển đổi.
`JsonUtil` dùng chung trong AI Processing Service cho JSON/hash. Entity dùng field private và factory; DTO nhỏ gắn chặt
với một interface/service được để dạng record bên trong, không tách file vô ích.

## Đọc test theo từng tình huống

Không cần đọc Docker, SQL hoặc transaction trước. Mở đúng method theo thứ tự:

1. `TicketAnalysisResultTest.parsesValidAnalysisOutput`: JSON từ model có bốn field → parse thành result →
   kiểm tra từng giá trị. Test này không cần DB/RabbitMQ.
2. `AnalysisIT.succeedsWhenModelReturnsValidJson`: tạo job QUEUED → execute → job SUCCEEDED.
3. `AnalysisIT.succeedsAfterRepairingInvalidOutput`: lần đầu model trả sai → lần hai trả đúng → tổng hai model call.
4. `AnalysisIT.reusesResultWhenCompletedJobIsExecutedAgain`: execute lại job đã xong → dùng kết quả cũ,
   không gọi model thêm và không tạo event trùng.
5. `TicketAnalysisIT.agentCanReadReceivedAnalysis`: Ticket nhận kết quả → agent GET và nhìn thấy gợi ý.
6. `TicketAnalysisIT.ignoresDuplicateEvent`: nhận lại cùng event → vẫn một analysis và một audit.
7. `TicketAnalysisIT.marksPreviousAnalysisStaleAfterContentChanges`: kết quả cho version 0 → ticket đổi
   sang version 1 → kết quả cũ có stale=true.

Mỗi test có ba phần, comment trong Java vẫn bằng tiếng Anh:

- `Given`: dữ liệu ban đầu và tình huống giả lập.
- `When`: lời gọi chức năng đang được kiểm tra.
- `Then`: kết quả phải đạt; `assertThat` kiểm tra giá trị, `verify` kiểm tra số lần gọi dependency.

Trong `AnalysisIT`, `languageModel` là mock: `when(...).thenReturn(...)` chỉ định model sẽ trả gì để kiểm thử
cả trường hợp đúng/sai một cách lặp lại được. PostgreSQL và RabbitMQ vẫn là container thật.
Test gọi `FakeLanguageModelAdapter` thực sự nằm trong `TicketAnalysisResultTest.fakeModelProducesDeterministicAnalysis`;
API với JWT ký thật vẫn được kiểm tra ở `AiJobIT`.

`@BeforeEach` chạy trước **mỗi** test, dù method setup được đặt ở cuối file. Setup và helper đã đặt dưới
các tình huống nghiệp vụ để dễ đọc; không có nghĩa test được phép chạy phụ thuộc nhau theo thứ tự.
Fixture JSON dùng text block, biến có tên cụ thể; không lồng tạo job vào execute hoặc SQL vào assertion.
Các helper chỉ chuẩn bị dữ liệu, đọc DB hoặc cài lỗi thử nghiệm; lời gọi nghiệp vụ và assertion chính vẫn nằm trong test.

Đọc sau cùng: các test RabbitMQ, rollback, concurrent execution và publisher lease ở phần cuối hai class IT.
Đây là kiểm tra an toàn hạ tầng, không phải điểm bắt đầu để học luồng phân tích ticket.

## Quy tắc quan trọng

- Execute chỉ nhận service JWT có scope ai:jobs, đúng tenant và đúng người đại diện của job.
- Tạo job vẫn là API DD-401; khi execute ANALYZE_TICKET cần subject 1–300 ký tự, description 1–20.000 ký tự,
  contentVersion là số nguyên không âm. Chỉ ba field này được gửi model; Worker phải cung cấp snapshot đúng ticket.
- Prompt ACTIVE lưu trong `ai.prompt_template`; global mặc định được seed ở V002. Prompt đã publish không được
  sửa nội dung/xóa tại chỗ. Mỗi job giữ version, checksum, model, system/user template và schema đã chọn.
- Output phải có đúng summary/category/priority/rationale, đều đúng kiểu; summary/rationale tối đa 1.000 ký tự.
  Không ép số thành chuỗi, không nhận markdown fence, enum lạ, key trùng hoặc JSON dư.
- Output sai: thêm một lần gọi yêu cầu sửa; tối đa hai model call cho một execution. Provider lỗi không phải lỗi
  schema và không chạy repair. Không lưu raw output lỗi hay thông báo provider có thể chứa secret.
- File mẫu dùng model fake; cấu hình provider khác chưa có adapter thì ứng dụng không khởi động, không âm thầm dùng fake.
- Model I/O không giữ transaction DB. Job state + result outbox commit nguyên tử. Broker chưa chạy/không có route:
  event vẫn PENDING và được gửi lại; scheduler claim bằng lease/token, không đánh dấu PUBLISHED khi chưa confirm.
- Ticket khóa theo tenant/ticket, chống trùng eventId và jobId; projection, dedup marker và audit cùng transaction.
  Audit actor NULL có nghĩa hệ thống, không giả làm người dùng.
- Gợi ý không thay category/priority/ETag/contentVersion. Result cũ vẫn lưu nhưng stale=true khi khác contentVersion.
  Khi event đến không theo thứ tự, ưu tiên contentVersion lớn hơn, rồi generatedAt, rồi jobId.
- AGENT/ADMIN mới đọc được gợi ý; CUSTOMER nhận 403, tenant khác nhận 404.
- Failure không có version hợp lệ lưu NULL và không che kết quả có version đã biết. Trước khi Worker request tracking
  được nối, NOT_REQUESTED chỉ có nghĩa chưa nhận result, không chứng minh không có job đang chạy.
- Poison event tới DLQ; lỗi tạm retry giới hạn ba lần. Chưa có công cụ replay DLQ hay lịch retry đầy đủ DD-501.
- Nếu process chết hoặc DB ghi completion thất bại sau model, job còn RUNNING; không tự chạy lại khi execute.
  Recovery/lease cho execution, timeout/budget/cost thật thuộc DD-404/501, không coi là đã hoàn tất hôm nay.

## Chạy local

Từ root, dùng hạ tầng hiện có:

```powershell
docker compose --env-file .env -f deploy/compose.yaml up -d postgres redis rabbitmq
```

Chạy Identity (8081), Ticket (8082) và AI Processing Service (8083) bằng profile local, working directory là root
đã dùng khi chạy thành công trước đó. Identity cần file key và cấu hình service credential trong note DD-401.
Rabbit mặc định local: platform/local-rabbitmq. Không đưa credential thật vào git.

Profile local bật `AI_RESULTS_ENABLED` ở AI Processing Service và `AI_ANALYSIS_CONSUMER_ENABLED` ở Ticket.
Ngoài local, hai tính năng tắt mặc định; muốn bật phải cấu hình rõ broker host/port/user/password.
Không cần bật Ticket outbox publisher để thử đường trả kết quả ngày 2; chưa có Worker nhận ticket.created.

### 1. Lấy ticket thật

Dùng API GET ticket bằng token người dùng hợp lệ để lấy ID, subject, description và contentVersion.
Không dùng ETag làm contentVersion: sửa priority có thể tăng ETag nhưng không đổi nội dung.

### 2. Lấy service token

Theo [DD-401](dd-401-ai-job-lifecycle.md), gọi Identity bằng HTTP Basic ai-worker.
Service token này chỉ dùng gọi internal AI Processing Service, không dùng gọi public Ticket API.

### 3. Tạo job (Postman, raw JSON)

```http
POST http://localhost:8083/internal/v1/ai-jobs
Authorization: Bearer <service-token>
Content-Type: application/json
```

Thay tenantId/requestedBy cho khớp delegation, subjectId bằng ticket thật và input bằng snapshot ticket đó.
Đổi jobId nếu thử yêu cầu khác; luôn dùng jobId trả về vì API có thể replay canonical job cũ.

```json
{
  "jobId": "40000000-0000-4000-8000-000000000002",
  "tenantId": "00000000-0000-4000-8000-000000000001",
  "jobType": "ANALYZE_TICKET",
  "subjectType": "TICKET",
  "subjectId": "20000000-0000-4000-8000-000000000001",
  "input": {
    "subject": "Cannot sign in",
    "description": "Password reset fails for the customer",
    "contentVersion": 0
  },
  "requestedBy": "00000000-0000-4000-8000-000000000103",
  "correlationId": "day2-analysis-01"
}
```

### 4. Chạy phân tích

```http
POST http://localhost:8083/internal/v1/ai-jobs/<jobId-returned>/execute
Authorization: Bearer <same-service-token>
```

Không có body. Nhận 200 SUCCEEDED với output, promptVersion, promptChecksum, model và modelCallCount.
Gọi lại không gọi model lần nữa. Có thể GET cùng jobId bằng API DD-401 để đối soát.
Kết quả đã lưu chưa đồng nghĩa Ticket đã nhận; outbox gửi bất đồng bộ.

### 5. Xem gợi ý bằng token AGENT/ADMIN

```http
GET http://localhost:8082/v1/tickets/<ticketId>/ai-analysis
Authorization: Bearer <agent-or-admin-user-token>
```

```json
{
  "jobId": "40000000-0000-4000-8000-000000000002",
  "status": "SUCCEEDED",
  "inputContentVersion": 0,
  "stale": false,
  "summary": "Cannot sign in",
  "suggestedCategory": "ACCOUNT",
  "suggestedPriority": "MEDIUM",
  "rationale": "Deterministic demo suggestion; a support agent must review it.",
  "promptVersion": "ticket-analysis/1.0.0",
  "model": "fake-ticket-analysis-v1",
  "errorCode": null,
  "generatedAt": "2026-12-02T17:00:00Z"
}
```

generatedAt là thời điểm thực tế, không cố định theo ví dụ. Nếu chưa có kết quả, đợi một nhịp publisher rồi GET lại.
Nếu mãi chưa có, xem `ai.outbox_event` và Rabbit queue `ticket.ai-analysis.q` / `ticket.ai-analysis.dlq`.

## Dữ liệu và kiểm thử

- AI V002: prompt, snapshot/usage summary trên job, result outbox.
- Ticket V005: `ticket.ticket_ai_analysis`, `ticket.processed_event`, audit system.
- Chỉ lưu số call/latency; chưa bịa token usage hoặc chi phí. Metric: ai.analysis.model.calls,
  ai.analysis.repairs, ai.analysis.validation.failures, ai.analysis.finished, ai.analysis.duration.
  Export dashboard/tracing đầy đủ thuộc DD-601.

```powershell
.\mvnw.cmd -B -pl services/ai-processing-service,services/ticket-service -am clean verify
```

Test dùng PostgreSQL/RabbitMQ riêng bằng Testcontainers, không ghi DB local. Kết quả kiểm chứng cuối cùng
được ghi trong task tracker khi build hoàn tất.

Kiểm chứng ngày 2026-12-02: root `spotless:apply clean verify` PASS toàn monorepo, 116 unit/security và
98 integration test (AI 33 + 29; Ticket 13 + 22; Identity 10 + 18; Knowledge 60 + 29).
Worker chỉ build, chưa có test/workflow riêng. Không tính Worker là đã triển khai.

Đã chạy thêm smoke bằng ba JAR thực tế với database/broker/Redis tạm riêng: Identity login và cấp service token,
Ticket tạo ticket, AI Processing Service execute SUCCEEDED, Rabbit chuyển result tới Ticket thành công.
Ticket giữ priority HIGH trong khi gợi ý MEDIUM; execute replay vẫn modelCallCount=1;
sửa description tăng contentVersion từ 0 lên 1 và gợi ý cũ chuyển stale=false → true.
Các process/container smoke đã dọn, không thay dữ liệu database local. Chưa commit/push.

Refactor test ngày 2026-12-03: chỉ sửa ba class test và hướng dẫn/convention, không đổi production code.
Giữ đầy đủ các tình huống schema, repair, bảo mật, dedup, stale, rollback, concurrency, lease và broker;
tách assertion theo từng mục đích, bổ sung case có tên riêng thay cho nhiều lỗi bị gộp trong một test.
Không tạo thêm class/base test/util class. Đã chạy `spotless:apply clean verify` cho hai module liên quan:
AI Processing Service 38 unit/security + 36 IT; Ticket 13 unit/security + 33 IT. Tổng 120 test đều PASS, không skipped.
Lượt này không chạy lại Identity/Knowledge hoặc smoke ba service vì không thay code nghiệp vụ.
