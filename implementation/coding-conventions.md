# Quy ước code và khung triển khai

## 1. Phân tầng

- Với chức năng mới, mặc định dùng luồng đơn giản: Controller -> Service -> Spring Data Repository -> Entity.
- Controller nhận request DTO, validate và trả response DTO; không chứa business logic. Có thể truyền request DTO trực tiếp vào service. Chỉ thêm command khi nó có mục đích riêng, không sao chép DTO chỉ để thêm một tầng.
- Service điều phối nghiệp vụ, phân quyền và xác định transaction boundary; được inject Spring Data repository trực tiếp.
- Entity có thể đồng thời là domain model, chứa các quy tắc như start/succeed/fail. Dùng field private, không mở setter tùy ý; tạo mới bằng factory và thay đổi bằng method nghiệp vụ.
- Không tách domain model/entity, repository port/adapter và mapper chỉ theo thói quen. Chỉ tách khi có nhu cầu cụ thể và giải thích được lợi ích ở thời điểm hiện tại.
- Vẫn dùng port/adapter cho tích hợp bên ngoài như model provider, object storage hoặc HTTP client khi cần cô lập thư viện và fake trong test.
- DD-401 áp dụng convention đơn giản này. Các service cũ được giữ nguyên cho đến khi có task refactor riêng; không đổi cả dự án trong một task chức năng.

## 2. Cách đặt tên

Với code mới, ưu tiên người mới đọc: `if/else` có ngoặc `{}`, biến trung gian có tên rõ vai trò,
không lồng nhiều phép gọi nghiệp vụ trong một biểu thức. Comment mô tả lý do/nghiệp vụ;
không tạo thêm class chỉ để chứa một method đang thuộc trách nhiệm của service hiện tại.

- Command: dùng động từ, ví dụ `CreateTicketCommand`.
- Result/query: `TicketDetail`, `TicketPageQuery`.
- Port: tên capability, ví dụ `LanguageModelPort`, `KnowledgeSearchPort`.
- Adapter: `<Technology><Capability>Adapter`, ví dụ `JpaTicketRepositoryAdapter`, `JpaTicketHistoryRepositoryAdapter`, `SpringAiLanguageModelAdapter`.
- Framework repository giữ framework trong tên, ví dụ `AiJobSpringDataRepository`; service có thể inject trực tiếp trong cấu trúc đơn giản. Không tạo thêm một interface chỉ lặp lại các method đó.
- Event: thì quá khứ và có version, ví dụ `TicketCreatedV1`.
- Error code: uppercase snake case ổn định.

## 3. Mẫu transaction

```java
@Transactional
public TicketId handle(CreateTicketCommand command, Principal principal) {
    policy.checkCreate(principal, command);
    var ticket = Ticket.create(ids.next(), numberGenerator.next(principal.tenantId()), command);
    repository.save(ticket);
    outbox.append(TicketCreatedV1.from(ticket, correlation.currentId()));
    return ticket.id();
}
```

Không publish trực tiếp tới RabbitMQ bên trong transaction này.

Ví dụ trên minh họa transaction nghiệp vụ; command/repository port trong các module cũ không phải lớp bắt buộc cho chức năng mới.
Nếu xử lý cạnh tranh bằng unique constraint, phải kết thúc transaction insert thất bại trước khi đọc record bên thắng trong transaction mới.
Entity dùng UUID do client cấp phải nhận diện đúng trạng thái mới, chẳng hạn `Persistable.isNew()`, để `saveAndFlush` insert thay vì merge đè record có sẵn.

## 4. Repository an toàn theo tenant

```java
public interface TicketRepository {
    Optional<Ticket> findById(TenantId tenantId, TicketId ticketId);
    Page<TicketSummary> search(TenantId tenantId, TicketFilter filter, PageRequest page);
    void save(Ticket ticket);
}
```

Code review phải từ chối thao tác tìm tenant entity không giới hạn theo tenant.

## 5. Problem response

Ánh xạ domain exception thành `application/problem+json` gồm `type`, `title`, HTTP `status`, `code` ổn định, `detail` an toàn, `instance`, `correlationId` và tùy chọn field violation. Không lộ stack trace, SQL hoặc provider response.

## 6. Quy tắc REST client

- Cấu hình rõ connect/read timeout.
- Truyền W3C trace context và correlation ID.
- Xác thực bằng service identity.
- Chỉ retry operation đã được xác định là idempotent/retryable.
- Chuyển remote failure thành typed exception tại adapter boundary.
- Dùng circuit breaker cho dependency model/knowledge.

## 7. Mẫu event handler

```java
@Transactional
public void handle(AiAnalysisCompletedV1 event) {
    if (!processedEventRepository.tryInsert(CONSUMER, event.eventId())) return;
    var ticket = repository.findById(event.tenantId(), event.ticketId())
        .orElseThrow(() -> new PermanentEventException("TICKET_NOT_FOUND"));
    ticket.project(event);
    audit.append(AuditEntry.aiAnalysisReceived(ticket, event));
}
```

## 8. DTO và validation

- Dùng Java record cho API/event DTO bất biến.
- Dùng Bean Validation cho transport shape; domain kiểm tra lại business rule.
- Cấu hình Jackson cho ISO date, enum string và giới hạn an toàn.
- Structured AI output dùng DTO/schema riêng, không dùng `Map<String,Object>` trong application code.

## 9. Logging

Dùng parameterized structured log. Gồm `event`, correlation ID, tenant ID, resource/job ID và error code ổn định. Tránh nội dung người dùng. Mỗi exception chỉ được log một lần tại handling boundary.

## 10. Chất lượng build

- Java formatter và import rule trong CI.
- SpotBugs/Error Prone hoặc tương đương.
- ArchUnit rule cho layer và dependency provider bị cấm.
- Quét lỗ hổng dependency và secret.
- Không dùng container tag `latest` hoặc production dependency chưa cố định phiên bản.

## 11. Test dễ đọc và dễ review

- Mỗi test tập trung vào một quy tắc hoặc một tình huống nghiệp vụ có tên rõ ràng; dùng `@DisplayName` tiếng Anh.
- Viết theo Given / When / Then, comment trong source bằng tiếng Anh. Biến chỉ rõ vai trò như queuedJob,
  completedJob, analysisResult và eventId; tránh tên mơ hồ như data, first, rows khi có tên chính xác hơn.
- Tách bước chuẩn bị và giá trị trung gian trước khi gọi service/assert; không lồng create/execute/query trong một câu.
- JSON mẫu dùng Java text block thay cho chuỗi dài phải escape từng dấu ngoặc kép.
- Đặt test nghiệp vụ cơ bản trước, test hạ tầng/cạnh tranh sau; setup/helper cuối file. Thứ tự đọc không phải
  thứ tự chạy: mỗi test phải độc lập và `@BeforeEach` luôn chạy trước mỗi test.
- Helper private chỉ cho fixture và thao tác hạ tầng dùng lại thật sự; không giấu business action/assertion chính
  sau nhiều lớp helper, không thêm base test class hay util class chỉ để giảm số dòng.
- Refactor test phải giữ tình huống bảo mật, chống trùng, rollback và giới hạn retry/repair, không bỏ assertion để làm test ngắn.
