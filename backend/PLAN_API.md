# PLAN-01 — API kế hoạch nháp

API-PLAN-01–04 sử dụng schema V5 và transaction ShoppingData đã có; không cần migration mới. Plan, selections, category links, audit và replay nằm trong PostgreSQL. HTTP service không gọi provider hoặc giữ transaction trong lúc chờ mạng. Backend local đang chạy cần restart để nạp route mới.

| API | Thành công | Hành vi |
|---|---|---|
| POST `/api/v1/plans` | 201 PlanView, Location | Decimal string budget>0/currency được hỗ trợ, 1–3 selections trong giới hạn Profile, ít nhất 1 category ACTIVE; tạo DRAFT/version1/revision0. |
| GET `/api/v1/plans` | 200 Page<Plan> | Chỉ owner, filter status, limit1–100/cursor; mới nhất trước, keyset created_at+id. Cursor gắn owner/filter. |
| GET `/api/v1/plans/{id}` | 200 PlanView | Items và tổng lấy từ nền DATA-00. ID không tồn tại/không thuộc owner cùng404. |
| PATCH `/api/v1/plans/{id}` | 200 PlanView | expected_version bắt buộc; chỉ budget/selections/category_ids được sửa. Một transaction tăng version một lần, no-op giữ version. |
| GET `/api/v1/retailers` | 200 Page<Reference> | API-REF-01, q/cursor/limit; code/logo_url nullable. Không seed retailer thật bằng dữ liệu mẫu. |
| GET `/api/v1/map/stores` | 200 map+next_cursor | Phần Store nội bộ của API-MAP-03: bbox tùy chọn (bỏ trống = danh sách không theo vị trí, gồm cả chi nhánh chưa có tọa độ; có bbox = chỉ store có tọa độ trong khung), q/retailer_ids/cursor/limit, public và private của owner. `location` có thể null. |
| GET `/api/v1/stores/{id}` | 200 Store | API-STORE-01, can_edit đúng owner; private của người khác404. |
| API-STORE-02–09 | theo hợp đồng 15.6 | Cửa hàng riêng và hàng/giá của nó (V17). Mọi thay đổi cần Idempotency-Key và `expected_version` của Store; cửa hàng chuỗi trả 403 READ_ONLY_STORE; có Store trong 50 m trả 409 DUPLICATE_STORE + `candidates`. |

Các route đều cần bearer. Mọi POST/PATCH Plan cần Idempotency-Key, owner lấy từ auth session. Retry cùng key/body/query trả kết quả trước khi kiểm version; key/payload khác409. Request không nhận owner/status/total/snapshot tùy ý. Sửa Plan đã FINALIZED hoặc trạng thái không cho phép trả INVALID_STATE; reopen/finalize thuộc task sau.

Selection cả chuỗi không được lặp cùng các chi nhánh của chuỗi đó. Store public chuỗi phải đúng retailer; private chỉ owner và có thể retailer_id null. Đổi context đánh dấu catalog FAILED và invalidate kết quả/revision phụ thuộc; response PLAN_CONTEXT_CHANGED nhắc review các món. Item không bị xóa. Budget/tổng dùng BigDecimal và MoneyRules, không qua float.

`GET /map/stores` gọi thêm Geoapify Places khi trang đầu có cả `bbox` và `retailer_ids`: chi nhánh tìm được lưu thành Store PUBLIC nguồn OSM, ID `geoapify:<place_id>`; đã có chi nhánh cùng chuỗi trong 100 m thì dùng lại. Khung có bán kính trên 25 km trả dữ liệu đã lưu kèm `AREA_TOO_LARGE`; provider lỗi trả dữ liệu đã lưu kèm `MAP_PROVIDER_UNAVAILABLE`. Không có `bbox` hoặc `retailer_ids` thì chỉ đọc Store đã lưu; danh sách không có `bbox` bỏ qua các chi nhánh `geoapify:`.

| API | Thành công | Hành vi |
|---|---|---|
| POST `/api/v1/map/nearest-stores` | 200 | `{start_location, retailer_ids 1–3}`; mỗi chuỗi một chi nhánh, tìm 10 km rồi 25 km. `estimate_kind`: ROUTED, STRAIGHT_LINE (matrix lỗi, không có thời gian) hoặc UNAVAILABLE (`store=null`). |
| POST `/api/v1/map/geocode` | 200 | `{query, bias?}`; không tìm thấy trả `results: []`. Địa chỉ không được lưu hay ghi log. |
| POST `/api/v1/map/reverse-geocode` | 200 | `{location}`; `result` có thể null. |

Chưa cấu hình khóa trả 503 `MAP_PROVIDER_UNCONFIGURED`, provider lỗi trả 503 `MAP_PROVIDER_UNAVAILABLE`.

## Request mẫu

ID dưới đây chỉ thuộc fixture test:

```json
{
  "budget": "500000",
  "currency": "VND",
  "selections": [{"retailer_id": "plan-retailer-a", "store_id": null}],
  "category_ids": ["plan-food"]
}
```

PATCH thêm expected_version và bỏ currency. Null không được dùng để xóa các nhóm input bắt buộc. Response giữ success/error envelope, field_errors/details và request_id theo15.6. Nền tiền/currency/V5 xem [DATA_FOUNDATION](DATA_FOUNDATION.md).

## Test và giới hạn

ShoppingPlansTest kiểm persistence, default Profile snapshot, strict input, chain/branch/private owner, no-op/version/replay, rollback, concurrent writer/create, state guard, pagination mới nhất trước, HTTP và cursor scope. Full backend90 tests đã đạt; 8 tests PLAN-01 xác nhận lại sau chỉnh thứ tự phân trang. Không skip database test.

ShoppingPlansPostmanTest chạy [collection](postman/plan01.postman_collection.json) qua Netty port tạm và PostgreSQL55432: **17 requests/51 assertions** đạt. Account/token/environment chỉ tạo tạm trong test rồi xóa, không export credentials. Collection có IDs synthetic, chỉ dùng cluster test; không chạy bằng account/database development. PlanTestFixtures và AuthFixtureServer nằm trong src/test, không đi vào runtime distribution. Android live dùng fixture18080 với fake mail.

Retailer/category/Store runtime chưa được nạp từ provider. API Draft không đồng nghĩa catalog đã tải hoặc UC-04 hoàn tất; CATALOG-01/PRICE-01/PROVIDER-00 còn phải nối SC-08. Agent không migrate/reset development5432, không restart tiến trình chứa secrets và không xác nhận provider thật. [Giao diện và ảnh](../Frontend/docs/plan/README.md).

## Session, History và Template (15/11/2026)

| API | Route | Ghi chú |
|---|---|---|
| API-SESSION-01 | `POST /plans/{plan_id}/shopping-sessions` `{expected_version, plan_revision}` → 201 SessionView + Location | Chỉ Plan FINALIZED với revision hiện hành; Plan → IN_PROGRESS. Đang có Session: 409 INVALID_STATE, `details.session_id`. `route_id` tùy chọn (xem mục Tuyến). |
| API-SESSION-02 | `GET /shopping-sessions/{session_id}` | `active_route` null nếu bắt đầu không theo tuyến; active_budget = PENDING + PURCHASED; purchased_total chỉ PURCHASED. |
| API-SESSION-03 | `PATCH /shopping-sessions/{session_id}/items/{session_item_id}/outcome` `{expected_version, status}` | status ∈ PENDING/PURCHASED/REMOVED_BY_USER, một phía của chuyển đổi phải là PENDING; không nhận giá. |
| API-SESSION-09 | `POST /shopping-sessions/{session_id}/complete` `{expected_version, confirmed_skip_pending_ids}` → `{session, history}` | Tập xác nhận phải khớp đúng PENDING, nếu không 409 PENDING_ITEMS_REQUIRE_CONFIRMATION + `details.pending_item_ids`. Đã complete: 409 INVALID_STATE + `details.history_id`. |
| API-HISTORY-01/02 | `GET /histories?from&to&limit&cursor`, `GET /histories/{history_id}` | Snapshot của owner, mới nhất trước. |
| API-TEMPLATE-01–04 | `POST /templates` `{name, source_plan_id | source_history_id}`, `GET /templates?q`, `GET /templates/{id}`, `DELETE /templates/{id}?expected_version` | Từ History chỉ lấy PURCHASED; không lưu giá; `items[].name` là tên hiển thị lúc lưu. |

Mọi mutation cần `Idempotency-Key`. Migration V12 tạo `shopping_templates`; backend development cần khởi động lại để Flyway áp dụng. Test: `ShoppingSessionsTest`.

### Dùng lại mẫu (TEMPLATE-02)

| API | Route | Ghi chú |
|---|---|---|
| API-TEMPLATE-05 | `POST /templates/{template_id}/reuse` `{expected_template_version, budget, currency, selections, category_ids}` → 202 Run + Location | Draft + job catalog cùng transaction; job chạy sau commit. Mẫu đổi version: 409 VERSION_CONFLICT. |
| API-TEMPLATE-06 | `GET /plans/{plan_id}/template-reuse-runs/{run_id}` | RUNNING/FAILED/SUCCEEDED theo catalog của Draft; `result.matches` EXACT (cùng product, ứng viên theo giá), EQUIVALENT (tên giống hệt theo quy tắc so sánh giá, `requires_confirmation=true`) hoặc MISSING; `items` là bản sao món của mẫu. |
| API-TEMPLATE-07 | `POST /plans/{plan_id}/template-matches/accept` `{expected_version, run_id, matches:[{template_item_id, offer_ref, expected_offer_version, quantity}]}` → PlanView | Chỉ đúng product của nhu cầu hoặc một ứng viên EQUIVALENT của Run, còn lại trả `NOT_A_MATCH`; mỗi món qua addItem; priority lấy từ mẫu; nguyên tử. |

V13 tạo `shopping_template_runs`.

### Thêm/thay món khi đang mua (SESSION-03, ROUTE-02, 22/12/2026)

| API | Route | Ghi chú |
|---|---|---|
| API-SESSION-04 | `POST /shopping-sessions/{session_id}/item-change-proposals` `{expected_version, kind: ADD hoặc REPLACE, item_id?, offer_ref, expected_offer_version, quantity, priority?}` → 201 | Chưa đổi gì trong Session. REPLACE cần món PENDING. Offer phải thuộc nơi mua của Plan. Không nhận `store_id`: nơi mua suy từ `offer_ref`. Mỗi Session tối đa một đề xuất, hết hạn sau 10 phút, đề xuất mới thay đề xuất cũ. |
| API-SESSION-05/07 | `GET`, `DELETE /shopping-sessions/{session_id}/item-change-proposals/{proposal_id}` | Đọc hoặc hủy đề xuất; hủy giữ nguyên món, tuyến và version. |
| API-ROUTE-04/05 | `POST /shopping-sessions/{session_id}/route-update-proposals` `{expected_version, item_change_proposal_id, start_location}` → 202; `GET .../{route_proposal_id}` | Cần khi `route_recalculation_required=true`. Tuyến mới chỉ qua nơi còn món PENDING, trạng thái trả về đã là READY hoặc FAILED. Chênh lệch so với phần còn lại của tuyến cũ, tính từ cùng vị trí. |
| API-SESSION-06 | `POST .../item-change-proposals/{proposal_id}/confirm` `{expected_version, route_proposal_id?, accept_route_change}` → SessionView | Món mới PENDING, món cũ REPLACED, tổng tiền và tuyến đổi trong cùng transaction. Thiếu tuyến đã đồng ý: 409 ROUTE_CONFIRMATION_REQUIRED; quá hạn: 409 PROPOSAL_EXPIRED. |

V16 tạo `shopping_item_proposals`; tuyến đề xuất nằm trong đó và chỉ thành dòng `shopping_routes` khi xác nhận.

## Tuyến mua sắm (ROUTE-01, 27/11/2026)

| API | Route | Ghi chú |
|---|---|---|
| API-ROUTE-01 | `POST /plans/{plan_id}/route-runs` `{expected_version, plan_revision, start_location:{latitude,longitude}, travel_mode?:"motorcycle", manual_stops?:[{retailer_id, location, place_id?, name?, address?}], skipped_retailer_ids?:[]}` → 202 Run + Location | Plan FINALIZED, revision hiện hành. Điểm dừng lấy từ allocation đã chốt (món tự thêm không có điểm dừng). Mỗi chuỗi: tìm Geoapify Places theo tên trong bán kính 10 km, 2 chi nhánh gần nhất; chọn chi nhánh + thứ tự bằng Route Matrix (`motorcycle`, ô null = không đi được), kết thúc ở cửa hàng cuối, không quay lại điểm đầu; rồi gọi Routing. Thời gian mỗi chặng là số của Geoapify nhưng tốc độ trung bình không quá 30 km/h (ước lượng, không phải giao thông trực tiếp). I/O bản đồ chạy ngoài transaction, lưu khi version/revision còn đúng. Run trả về đã SUCCEEDED hoặc FAILED (`NO_STORE_FOUND`, `ROUTE_UNAVAILABLE`, `MAP_PROVIDER_UNAVAILABLE`) kèm `missing_retailer_ids`. Chi nhánh người dùng chọn (`place_id`) hoặc điểm tự đặt được dùng nguyên, chỉ xếp thứ tự. Chuỗi trong `skipped_retailer_ids` không vào tuyến (cảnh báo `STORE_SKIPPED`); bỏ hết: 422 `NO_ROUTE_STOPS`. Thiếu `GEOAPIFY_API_KEY`: 503 `MAP_PROVIDER_UNCONFIGURED`. |
| Ứng viên chi nhánh | `GET /plans/{plan_id}/route-candidates?latitude&longitude&radius_m` (10000 mặc định hoặc 25000) | Chỉ đọc. Mỗi chuỗi của allocation đã chốt: tối đa 5 chi nhánh Places gần nhất (`place_id`, tên, địa chỉ, `distance_meters` đường thẳng); chi nhánh đã chốt trong Plan là ứng viên duy nhất. 503 `MAP_PROVIDER_UNCONFIGURED`/`MAP_PROVIDER_UNAVAILABLE`. |
| API-ROUTE-02 | `GET /plans/{plan_id}/route-runs/{run_id}` | `result` là Route khi SUCCEEDED; `status` của Route theo vòng đời READY → ACTIVE (Start Session) → COMPLETED (complete), INVALIDATED khi reopen. |
| API-SESSION-01/02 | `route_id` | Chỉ Route READY của đúng revision và version Plan; khác đi trả 409 INVALID_STATE + `details.route_status`. `active_route` trả Route đầy đủ. |
| API-COMPARE-02 | `GET /plans/{plan_id}/basket-comparisons` | Chỉ đọc. Mỗi nơi mua một giỏ; món thiếu giá dùng được thì `total` null. |
| API-OPT-01/02 | `POST /plans/{plan_id}/optimization-runs` `{expected_version, mode, start_location?}` → 202 Run; `GET …/{run_id}` | Tính xong trước khi trả 202, không đổi danh sách. `savings` âm khi phương án đắt hơn (Thuận tiện). Không có vị trí hoặc bản đồ lỗi thì thời gian đi null. Plan đổi thì Run INVALIDATED, `result` null. |
| API-OPT-03 | `POST …/{run_id}/accept` `{expected_version, option_id, action_ids, confirmed_essential_action_ids}` → 200 PlanView | Áp dụng đúng các action đã chọn trong một transaction. 409 `ESSENTIAL_CONFIRMATION_REQUIRED` + `details.action_ids`; 409 `RESULT_STALE` khi Plan hoặc giá đã đổi, Run quá 24 giờ. |
| API-SUGGEST-01/02 | `POST /plans/{plan_id}/suggestion-runs` `{expected_version}` → 202 Run; `GET …/{run_id}` | Tính xong trước khi trả 202, không đổi danh sách. Món đã mua (nhiều lần trước) rồi tới thương hiệu/nhóm hàng ưa thích; bỏ món muốn tránh, đã có, hết hàng, giá quá 7 ngày; tối đa 10. Plan DRAFT 409 `INVALID_STATE`; không có gì để gợi ý 422 `NO_VALID_OPTIONS`. |
| API-SUGGEST-03 | `POST …/{run_id}/accept` `{expected_version, suggestion_ids}` → 200 PlanView | Thêm đúng các gợi ý đã chọn trong một transaction. 409 `RESULT_STALE` khi Plan hoặc giá đã đổi, Run quá 24 giờ. |

Khác hợp đồng 15.6.9: `manual_stops` thay cho `store_bindings` (điểm người dùng đặt chỉ lưu trong tuyến, không tạo Store); cửa hàng riêng là điểm dừng có `retailer_id` null và `store_id`; Run tính xong trước khi trả 202. Chưa làm: API-ROUTE-03, API-SESSION-08 (đánh dấu ghé điểm dừng). V14 tạo `shopping_routes` và cột `shopping_sessions.route_id`. Places: Geoapify áp `limit` trước khi lọc tên, nên adapter luôn hỏi `limit=500` rồi tự cắt; thêm loại `shopping_mall`/`department_store` vì Emart/Lotte Mart được OSM gắn loại này (kiểm chứng thật 29/11/2026). Test: `RoutePlannerTest`, `ShoppingSessionsTest.route*`.
