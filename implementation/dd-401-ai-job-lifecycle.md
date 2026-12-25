# DD-401 Quản lý công việc AI

DD-401 lưu một yêu cầu AI thành một công việc có trạng thái để gửi lại request không tạo việc trùng.
Ví dụ yêu cầu phân tích ticket A tạo job J1 ở trạng thái QUEUED. Gửi lại cùng yêu cầu vẫn nhận J1.
Cùng J1 nhưng đổi nội dung hoặc đối tượng thì trả 409. Chưa có pipeline gọi model trong task này.

## Thứ tự đọc source

1. `AiJobIT`: xem ví dụ request mới, replay, xung đột và hai request đồng thời.
2. `AiJobInternalController`: hai API tạo và tra cứu job; response không chứa input nhạy cảm.
3. `AiJobService.create`: so tenant/người yêu cầu với token, tính hash, tạo candidate QUEUED và gọi repository trực tiếp.
4. `AiJobInputHasher`: sắp field JSON trước khi hash, không sửa nội dung chuỗi hoặc thứ tự array.
5. `AiJobService.createOrReplay/findExisting`: tìm việc có sẵn, insert nếu chưa có, đọc lại bên thắng nếu cạnh tranh.
6. `AiJob`: entity duy nhất, vừa ánh xạ DB vừa giữ quy tắc create/start/succeed/fail; getter trả bản sao JSON.
7. `AiJobService.tryStart/succeed/fail` và `AiJobSpringDataRepository.findForUpdate`: khóa dòng DB trước khi đổi trạng thái.
8. `V001__ai_jobs.sql`: dữ liệu lưu và constraint bảo vệ; refactor không đổi schema hoặc API.
9. Hai `SecurityConfiguration` của Identity/AI Processing Service, `ServiceTokenService` và `ServiceJwtClaimsValidator`.

Luồng chính là Controller -> Service -> Spring Data Repository -> AiJob. Không có repository port,
adapter trung gian hoặc mapping domain/entity riêng. Đã bỏ ba file trung gian của bản triển khai đầu tiên.
Repository chỉ khai báo query; service quản lý transaction và gọi method nghiệp vụ trên entity.
Không dùng SQL/JDBC để tạo/cập nhật job. AiJob triển khai `Persistable`: instance tạo từ factory là mới;
sau khi insert hoặc load từ DB, callback đổi cờ isNew thành false. Vì vậy `saveAndFlush` insert job mới
thay vì merge đè record dùng cùng UUID. Các method nghiệp vụ không cho sửa metadata/input gốc.

## Nhận yêu cầu và chống trùng

`POST /internal/v1/ai-jobs` nhận jobId từ Worker. Body tenantId/requestedBy chỉ là bản lặp lại delegation;
phải khớp `tid`/`principal_id` đã được Identity ký, không phải nguồn xác định quyền.

Hash SHA-256 gồm tenant, job type, subject type/ID, requestedBy và input. Không gồm jobId hoặc correlationId.
JSON object được sắp tên field đệ quy; array giữ thứ tự; số tương đương như 10 và 10.0 cùng hash.
Whitespace bên trong chuỗi vẫn có ý nghĩa. Input phải là object không rỗng, tối đa 64 KiB sau serialize.
HTTP parser từ chối field DTO lạ, key JSON trùng, nesting trên 32 và chuỗi/số quá lớn.

- Cùng jobId/cùng hash: trả record đã lưu, không ghi đè trạng thái hoặc correlationId.
- Cùng jobId/khác hash: 409 AI_JOB_INPUT_CONFLICT.
- Khác jobId/cùng logical input: trả canonical job có sẵn theo unique constraint của design.
  Luôn dùng jobId/Location trả về; ID dư không được lưu thành alias và GET ID đó có thể trả 404.
- Cùng ID đã dùng ở tenant khác: không đọc dữ liệu tenant đó, trả lỗi ID conflict an toàn.
- QUEUED/RUNNING trả 202; SUCCEEDED/FAILED trả 200 khi replay. FAILED không tự chạy lại.

Unique constraint ở DB là ranh giới chống trùng. Bên thua insert phải rollback transaction cũ trước khi đọc
record bên thắng trong transaction mới; không bắt lỗi unique rồi tiếp tục query trên transaction đã lỗi.

## Vòng đời

QUEUED chuyển RUNNING, sau đó SUCCEEDED hoặc FAILED. Chỉ một lời gọi tryStart nhận được job;
lời gọi khác nhận Optional.empty, không được dùng việc đọc thấy RUNNING làm quyền chạy lại.
Completion giống hệt là no-op; completion khác hoặc chuyển ngược trạng thái bị từ chối.
FAILED chỉ lưu mã lỗi ổn định, không lưu raw provider response làm error message.

Các method chạy/kết thúc chỉ dành cho pipeline Java được tin cậy, không có API HTTP cho client tự đổi trạng thái.
DD-402/403 sẽ gọi chúng và bổ sung output schema, prompt/model snapshot, usage và result outbox cùng transaction.
DD-401 chưa có runner: request mới sẽ ở QUEUED. Khôi phục job RUNNING khi process chết, execution lease,
retry/reconciliation và consumer sẽ được hoàn thiện cùng DD-404/501; không tự reset job ở POST.

## Xác thực service

Identity có `POST /internal/v1/service-tokens`, tắt mặc định. Khi bật, chỉ nhận HTTP Basic của ai-worker;
password lưu cấu hình dạng bcrypt, có danh sách tenant được phép rõ ràng. Worker là trusted backend có quyền
delegation trong danh sách đó; không được đưa credential cho browser hay người dùng cuối.

Identity kiểm tra người được đại diện thuộc tenant, còn đủ điều kiện đăng nhập và có role, rồi ký token RS256:
subject ai-worker, audience ai-internal, scope ai:jobs, thời hạn 300 giây, tid/principal_id/roles.
Không phát refresh token. Chỉ Identity giữ private key. AI Processing Service xác minh qua JWKS và kiểm tra issuer,
expiry, subject, audience, scope và delegation. User access token không được gọi hai internal endpoint này.
GET job còn yêu cầu đúng người được đại diện để không trả output cho user khác trong cùng tenant.

Cần TLS và private network ngoài localhost. Credential này chưa cấp token Knowledge search; phần đó cần
thêm quyền ai-processing-service và kiểm tra delegation khi triển khai DD-403.

## Chạy local và thử bằng Postman

Chạy PostgreSQL bằng Compose từ root:

```powershell
docker compose --env-file .env -f deploy/compose.yaml up -d postgres redis
```

Identity local dùng Redis cho login/refresh. AI Processing DD-401 chỉ cần PostgreSQL, không cần RabbitMQ,
Redis hoặc model provider để tạo/tra cứu job. Chạy hai application bằng IntelliJ với argument:

```text
--spring.profiles.active=local
```

Để bật cấp service token, tạo bcrypt hash cho secret tự chọn. Có thể chạy dòng Java dưới trong IntelliJ
Scratch với classpath Identity Service; không commit secret thật hoặc hash cấu hình môi trường:

```java
new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(12).encode("your-own-worker-secret");
```

Thêm các environment variable vào cấu hình chạy Identity:

```text
SERVICE_CLIENT_ENABLED=true
WORKER_CLIENT_PASSWORD_HASH=<bcrypt hash>
WORKER_CLIENT_TENANT_IDS=00000000-0000-4000-8000-000000000001
```

Với user demo tồn tại ở tenant đó, lấy token:

```http
POST http://localhost:8081/internal/v1/service-tokens
Content-Type: application/json
```

Postman Authorization chọn Basic Auth: username `ai-worker`, password là secret vừa tạo hash.

```json
{
  "tenantId": "00000000-0000-4000-8000-000000000001",
  "requestedBy": "00000000-0000-4000-8000-000000000103"
}
```

Copy accessToken từ response, không dùng accessToken login người dùng:

```http
POST http://localhost:8083/internal/v1/ai-jobs
Authorization: Bearer <service accessToken>
Content-Type: application/json
```

```json
{
  "jobId": "40000000-0000-4000-8000-000000000001",
  "tenantId": "00000000-0000-4000-8000-000000000001",
  "jobType": "ANALYZE_TICKET",
  "subjectType": "TICKET",
  "subjectId": "20000000-0000-4000-8000-000000000001",
  "input": {
    "subject": "Cannot sign in",
    "description": "The customer cannot sign in after resetting the password"
  },
  "requestedBy": "00000000-0000-4000-8000-000000000103",
  "correlationId": "dd401-demo-01"
}
```

Nhận 202/QUEUED. Gửi lại giữ một record. Đổi input nhưng giữ jobId nhận 409. Tra cứu bằng cùng service token:

```http
GET http://localhost:8083/internal/v1/ai-jobs/40000000-0000-4000-8000-000000000001
Authorization: Bearer <service accessToken>
```

DD-401 chưa đối soát subjectId với Ticket Service; trusted Worker phải chuyển đúng snapshot đã xác minh.
Không dùng endpoint này để tự chọn ticket của tenant khác. Schema input theo job type và ACL retrieval
được bổ sung trong DD-402/403; việc snapshot hóa input hiện tại không chứng minh ticket tồn tại.

## Kiểm thử

```powershell
.\mvnw.cmd -B -pl services/identity-service,services/ai-processing-service -am clean verify
```

Integration test dùng PostgreSQL/Redis riêng qua Testcontainers và RSA/JWKS thử nghiệm, không ghi database local.
Các tình huống gồm replay, hash đổi thứ tự field, xung đột input, concurrent create/start, terminal completion,
tenant/delegation, JWT sai issuer/audience/caller/expiry/scope, Identity credential/allowlist và input không hợp lệ.
Không log hoặc trả input snapshot trong response. Retention/ẩn danh input sau 30 ngày là phần vận hành cần nối sau.

Trước refactor ngày 2026-12-01: `spotless:apply clean verify` từ root thành công cho toàn monorepo.
Sau kiểm tra cuối về lỗi mở transaction và ID trùng giữa tenant, chạy lại
`-pl services/ai-processing-service -am spotless:apply clean verify` thành công với 22 unit/security test
và 15 integration test. Identity có 10 unit test và 18 integration test thành công; không test nào bị skip.
Hai contract OpenAPI và các YAML cấu hình đã parse với kiểm tra key trùng. Bàn giao commit DD-401 ngày 2026-12-02; chưa push.

Sau refactor cùng ngày, chạy lại `-pl services/ai-processing-service -am spotless:apply clean verify`
thành công: 22 unit/security test và 15 integration test, không skip. Test concurrency vẫn kiểm tra hai
request cùng ID/cùng input, khác ID/cùng input, cùng ID/khác input, ID trùng giữa tenant và claim đồng thời.
API, hash, bảng DB và các mã lỗi giữ nguyên; chỉ đổi tổ chức code và cách JPA quản lý entity.
