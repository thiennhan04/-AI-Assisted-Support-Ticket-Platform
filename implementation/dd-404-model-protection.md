# DD-404 — Gọi AI có giới hạn và theo dõi chi phí

## 1. Chức năng này làm gì?

DD-402/403 đã biết gọi AI. DD-404 thêm “hàng rào” trước và sau mỗi lần gọi:

1. Input quá lớn → từ chối trước khi gọi.
2. Provider đang lỗi liên tục → tạm ngừng gọi (circuit breaker).
3. Tenant không đủ ngân sách → job FAILED với `BUDGET_EXCEEDED`, không gọi provider.
4. Được phép gọi → giữ chỗ tiền tối đa, gọi với timeout và số lần retry hữu hạn.
5. Có kết quả → ghi token/thời gian/chi phí và trả phần tiền giữ chỗ chưa dùng.

Ticket CRUD không gọi model trực tiếp và không phụ thuộc bộ bảo vệ này. AI lỗi vẫn là kết quả job lỗi an toàn,
không phải lý do rollback việc tạo/sửa ticket. Result outbox và job terminal vẫn commit cùng transaction như trước.

## 2. Thứ tự đọc cho fresher

| Đọc | File / method | Câu hỏi cần hiểu |
|---|---|---|
| 1 | `AnalysisService.generateAnalysis`, `DraftReplyService.generateDraft` | Luồng cũ chuyển sang gọi `modelCalls.generate(job, request)` ở đâu? |
| 2 | `ModelCallService.generate` | Input được giới hạn ra sao? Có được retry không? |
| 3 | `ModelCallService.attempt` | Kiểm tra circuit → giữ chỗ tiền → gọi model → chốt usage như thế nào? |
| 4 | `ModelUsageService.reserve`, `settle` | Giữ tiền trước và tính tiền sau ra sao? |
| 5 | `HttpLanguageModelAdapter.generate` | Request HTTP và usage từ gateway trông như thế nào? |
| 6 | `AiJobResponse`, migration AI `V004__model_usage_and_budget.sql` | Kết quả được lưu/trả về ở đâu? |

Không thêm command/repository/entity/mapper trung gian cho từng lớp. Hai service mới có trách nhiệm riêng:
`ModelCallService` quản lý **việc gọi**; `ModelUsageService` quản lý **sổ tiền**.
SQL chỉ tập trung trong service lưu trữ vì cập nhật ngân sách cần phép cộng có điều kiện nguyên tử.
Lambda ở executor là “công việc sẽ chạy trên thread gọi model”; lambda transaction là “phần ghi DB cần commit cùng nhau”.

## 3. Retry không phải repair

Ví dụ `AI_MAX_RETRIES=1`:

- Kết nối chưa gửi được request → được thử thêm một lần.
- Đã gửi nhưng mất kết nối/timeout → chỉ retry nếu gateway bảo đảm idempotency; mặc định không.
- AI trả JSON sai schema → pipeline cho tối đa **một repair**, dùng request ID khác.
- Provider từ chối xác thực, trả JSON gateway hỏng, hoặc lỗi không xác định → không tự retry transport.

`jobId:initial` giữ nguyên qua retry; `jobId:repair` là lượt yêu cầu sửa. Gateway phải hỗ trợ khóa idempotency
thật sự trước khi bật `AI_MODEL_IDEMPOTENCY_SUPPORTED=true`. Header không tự tạo ra tính năng chống tính phí trùng.
Mỗi physical attempt vẫn có reservation riêng; khi provider có thể đã tính tiền, hệ thống giữ phí tối đa bảo thủ.
Nếu gateway trả lại usage cũ khi dedup, báo cáo nội bộ có thể cao hơn hóa đơn; cần đối soát, không gọi đó là tiền thực tế.

`modelCallCount` = số lượt initial/repair đã vào provider (0–2).
`providerAttemptCount` = số physical attempts (kể cả lỗi kết nối), có thể lớn hơn 2 do retry.
Ledger `SUCCEEDED` nghĩa là provider đã trả output/usage hợp lệ; job vẫn có thể FAILED nếu nội dung sai schema/citation.
Mặc định tối đa 2 schema passes × 2 attempts = 4 lần vào adapter. Giới hạn retry cấu hình tối đa 2.
Thời gian chờ mỗi attempt mặc định 5 giây; retry nghỉ 100ms. Tăng các giá trị phải tính lại timeout Worker
(mặc định 60 giây), gồm cả Knowledge retrieval, DB/Redis và repair; không mặc định toàn job có deadline cứng 5 giây.

Circuit breaker đếm lỗi provider liên tiếp trong **một instance**, mặc định 3 lỗi thì ngắt 30 giây.
Hết thời gian chỉ cho một lượt thăm dò; thành công thì mở lại, thất bại thì chờ tiếp.
Đây không phải circuit toàn cụm. Job đã FAILED vẫn terminal; DD-404 không tự lấy lại job RUNNING.

Pool model có tối đa 4 thread, không có hàng đợi vô hạn. Timeout hủy việc chờ và yêu cầu ngắt thread;
nếu client/provider không chịu ngắt, nó tiếp tục chiếm một slot, request khác bị `AI_MODEL_BUSY`.
Kết quả đến muộn không sửa ledger/job lần nữa.

## 4. Ngân sách và cách tính tiền

Ngân sách theo **tenant + ngày UTC**. Mặc định 5 USD/ngày, cùng cấu hình hạn mức cho các tenant.
PostgreSQL là nguồn chính; Redis giữ mirror `{version, used}`. Lua không cho bản mirror cũ đè bản mới.
Hai job cùng giữ tiền phải qua UPDATE có điều kiện trong DB, nên không thể cùng chi tiêu phần tiền còn lại.

Ví dụ một request giữ chỗ 0,01 USD, sau đó usage chỉ hết 0,003 USD:

1. Trước khi gọi: `reserved += 0,01`.
2. Thành công: `reserved -= 0,01`, `spent += 0,003`.
3. Có thêm 0,007 USD khả dụng cho request sau.

Tiền lưu bằng số nguyên micro-USD (1 USD = 1.000.000 micro-USD), làm tròn lên mỗi attempt.
Input thường và cached input tính mức giá riêng; cached tokens là một phần của tổng input, không cộng lần hai.
Giá do cấu hình cung cấp, không tự lấy giá nhà cung cấp. `estimatedCostUsd` luôn là ước tính, không phải hóa đơn.

Reservation dùng trần input bảo thủ: số byte UTF-8 của prompt/schema + 512 token framing, cùng max output.
Gateway phải bảo đảm tokenizer byte-level và không tự thêm prompt vượt overhead này. Đây không phải tokenizer chính xác
cho mọi nhà cung cấp; nếu đổi gateway/tokenizer, cần điều chỉnh cách ước lượng trước khi dùng production.
Usage trả về vượt giới hạn sẽ bị từ chối và giữ mức phí đã đặt chỗ, nhưng không thể ngăn một gateway sai hợp đồng tính thêm tiền.

- Redis lỗi: chặn trước model với `AI_BUDGET_UNAVAILABLE`, không âm thầm bỏ qua ngân sách.
- Redis mất key: DB vẫn giữ tiền đã dùng; `ModelUsageService.reconcile(tenant, day)` dựng lại mirror từ DB.
- Timeout/kết quả không rõ: coi phần đã giữ là đã tiêu, vì provider có thể đã tính phí.
- Process chết sau reservation: record RESERVED giữ nguyên, **không tự hoàn tiền theo TTL**.
  Operator cần đối soát usage/billing thật trước khi điều chỉnh ledger trong transaction và reconcile mirror.
  Không thêm endpoint public để xóa chi phí. Recovery job/queue thuộc DD-501.
- Ledger đã commit nhưng mirror update lỗi: không lặp lại provider; admission sau đọc/đối soát DB khi cần.
- Nếu chưa chốt được ledger và row vẫn RESERVED, phần giữ chỗ được tính vào chi phí ước tính; không coi bằng 0.
- Ledger ghi phí độc lập với transaction finish/outbox: rollback finish không làm mất dấu tiền đã gọi.

## 5. Cấu hình và gateway HTTP

Local mặc định `AI_PROVIDER=fake`, không gọi model trả phí; token fake chỉ ước lượng, giá mặc định 0.
Ngân sách vẫn bật và cần Redis local theo `application-local.yml`. Test cũ có thể tắt ngân sách **chỉ trong fake mode**.
HTTP mode bắt buộc bật budget, có key/model và input/output prices > 0; HTTPS trừ localhost.
`.env` không tự được Spring đọc nếu chạy IDE: truyền env vào Run Configuration hoặc dùng script khởi động hiện có.

Các biến chính có trong `.env.example`: `AI_REQUEST_TIMEOUT`, `AI_MAX_RETRIES`, `AI_RETRY_DELAY`,
`AI_CIRCUIT_FAILURE_THRESHOLD`, `AI_CIRCUIT_OPEN_DURATION`, `AI_MAX_CONCURRENT_CALLS`,
`AI_MAX_INPUT_TOKENS`, `AI_MAX_OUTPUT_TOKENS`, `AI_DAILY_TENANT_BUDGET_USD`,
`AI_INPUT_USD_PER_MILLION`, `AI_OUTPUT_USD_PER_MILLION`, `AI_CACHED_INPUT_USD_PER_MILLION`.
Không commit API key; inject secret từ runtime.

**HTTP adapter dùng gateway riêng, không phải OpenAI/Anthropic native API.** Không chỉ thay URL vendor rồi kỳ vọng chạy.
Gateway cần chuyển hợp đồng sau sang provider thật, áp dụng `maxOutputTokens`, idempotency nếu được bật,
và trả usage thật. POST `AI_MODEL_URL`:

```json
{
  "model": "configured-model",
  "systemPrompt": "...",
  "userPrompt": "...",
  "outputSchema": {},
  "maxOutputTokens": 1500
}
```

Headers: `Authorization: Bearer <key>`, `Idempotency-Key: <jobId>:initial|repair`,
`X-Correlation-ID`, và `traceparent` hợp lệ nếu request vào có sẵn.

Response (output là **chuỗi JSON**, không phải object):

```json
{
  "output": "{\"summary\":\"Cannot sign in\",\"category\":\"ACCOUNT\",\"priority\":\"HIGH\",\"rationale\":\"Login problem\"}",
  "inputTokens": 100,
  "outputTokens": 35,
  "cachedInputTokens": 20
}
```

Không có usage sẽ không được giả định là gọi miễn phí. Không lưu raw prompt/output/key/remote exception trong usage.
GET job nội bộ bổ sung input/output/cached tokens, estimatedCostUsd, usageEstimated và providerAttemptCount.
Execute trả HTTP 200 với job FAILED khi budget/provider bị chặn, giữ contract trạng thái hiện có; không thêm REJECTED.

## 6. Test nên đọc

- `ModelCallPolicyTest`: success → retry an toàn → không retry mù → circuit → timeout/pool.
- `HttpLanguageModelAdapterTest`: gateway local, header/usage, lỗi HTTP/JSON/cấu hình; không dùng API trả phí.
- `ModelBudgetIT`: PostgreSQL + Redis riêng; hết budget, tính phí, repair/retry, cạnh tranh, mất cache, UTC rollover.
- `AnalysisIT`/`DraftReplyIT`: giữ test cũ về tenant/claim/rollback/citation; fake budget tắt riêng để không phụ thuộc Redis.

Lệnh: `./mvnw -o -pl services/ai-processing-service -am clean verify` (Windows dùng `mvnw.cmd`).
Docker phải chạy để integration test không bị lỗi khởi động môi trường.

Kiểm chứng ngày 2026-12-27: root offline `clean verify` PASS, **327 test** (0 failure/error/skipped).
AI Processing có 69 unit + 67 integration test. 30 test mới thuộc DD-404.
Đối chiếu hash 334 file Java/SQL/YAML/build giữa workspace và bản test tách IDE: không khác biệt.
Log: `.local/dd404-root-verify.log`. Không gọi model trả phí, không chạy migration trên DB local của người dùng.
Restart `ai-processing-service` khi muốn test local để Flyway tự áp dụng V004; Redis local cần đang chạy.
