package com.controlresell.sdk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.controlresell.sdk.generated.model.Item;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The hand-written layer, against a local stub server. */
class ControlResellTest {
  private static final String KEY = "cr_test_secret";
  private static final String ME = "{\"id\":1,\"username\":\"seller\",\"currency\":\"EUR\",\"unknownField\":true}";

  static final class Reply {
    final int status;
    final String body;
    final String[] headers;

    Reply(int status, String body, String... headers) {
      this.status = status;
      this.body = body;
      this.headers = headers;
    }
  }

  private HttpServer server;
  private final List<HttpExchange> exchanges = new CopyOnWriteArrayList<>();
  private final List<String> keys = new CopyOnWriteArrayList<>();
  private final List<String> queries = new CopyOnWriteArrayList<>();
  private final List<String> userAgents = new CopyOnWriteArrayList<>();
  private final List<String> authorizations = new CopyOnWriteArrayList<>();
  private final List<String> bodies = new CopyOnWriteArrayList<>();

  @AfterEach
  void stop() {
    if (server != null) server.stop(0);
  }

  private ControlResell client(Function<Integer, Reply> handler) throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      int n = exchanges.size() + 1;
      exchanges.add(exchange);
      keys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
      queries.add(String.valueOf(exchange.getRequestURI().getQuery()));
      userAgents.add(exchange.getRequestHeaders().getFirst("User-Agent"));
      authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
      bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
      Reply reply = handler.apply(n);
      byte[] body = reply.body.getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().add("Content-Type", "application/json");
      for (int i = 0; i + 1 < reply.headers.length; i += 2) {
        exchange.getResponseHeaders().add(reply.headers[i], reply.headers[i + 1]);
      }
      exchange.sendResponseHeaders(reply.status, body.length);
      exchange.getResponseBody().write(body);
      exchange.close();
    });
    server.start();
    return ControlResell.builder()
        .apiKey(KEY)
        .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .retry(new RetryPolicy(2, Duration.ofMillis(1), Duration.ofMillis(5)))
        .build();
  }

  private static String envelope(String code) {
    return "{\"error\":{\"code\":\"" + code + "\",\"message\":\"m\",\"params\":{},\"requestId\":\"req-1\"}}";
  }

  private static String item(long id, String sex) {
    return "{\"id\":" + id + ",\"name\":\"n\",\"sku\":null,\"description\":null,\"photos\":[],\"categoryId\":null,"
        + "\"brandId\":null,\"sizeId\":null,\"colorIds\":[],\"state\":null,\"sex\":\"" + sex + "\",\"labels\":[],"
        + "\"sold\":false,\"estimatedPrice\":{\"amount\":\"12.50\",\"currency\":\"EUR\"},\"purchasePrice\":null,"
        + "\"purchaseDate\":null,\"sellingPrice\":null,\"sellingDate\":null,\"createdAt\":\"2026-10-20T10:00:00Z\","
        + "\"updatedAt\":\"2026-10-20T10:00:00Z\",\"unknownField\":1}";
  }

  @Test
  void aCallSendsTheKeyAndTheUserAgent() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, ME));
    assertEquals("seller", sdk.me().get().getUsername());
    assertEquals("Bearer " + KEY, authorizations.get(0));
    assertEquals("controlresell-java/" + ControlResell.VERSION, userAgents.get(0));
  }

  @Test
  void anErrorIsTypedByItsStatusWithItsCodeAndRequestId() throws Exception {
    ControlResell sdk = client(n -> new Reply(404, envelope("item_not_found")));
    ControlResellError.NotFound e = assertThrows(ControlResellError.NotFound.class, () -> sdk.items().get(1));
    assertEquals("item_not_found", e.code());
    assertEquals("req-1", e.requestId());
    assertFalse(e.getMessage().contains(KEY), "the key never appears in an error");
  }

  @Test
  void aRateLimitIsRetriedAfterRetryAfterThenSucceeds() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(429, envelope("rate_limited"), "Retry-After", "0")
        : new Reply(200, "{\"data\":[],\"nextCursor\":null}"));
    sdk.accounts().list(null, null);
    assertEquals(2, exchanges.size());
  }

  @Test
  void aRateLimitAfterTheRetriesIsARateLimitError() throws Exception {
    ControlResell sdk = client(n -> new Reply(429, envelope("rate_limited"), "Retry-After", "0"));
    ControlResellError.RateLimit e =
        assertThrows(ControlResellError.RateLimit.class, () -> sdk.accounts().list(null, null));
    assertEquals(0L, e.retryAfterSeconds());
    assertEquals(3, exchanges.size(), "the first attempt and two retries");
  }

  @Test
  void aPostKeepsTheSameIdempotencyKeyAcrossRetries() throws Exception {
    ControlResell sdk = client(n -> n < 3 ? new Reply(503, envelope("idempotency_unavailable")) : new Reply(200, ME));
    // a write call of a route the SDK does not wrap yet: only the key header is of interest here
    sdk.call(true, headers -> {
      java.net.http.HttpRequest.Builder r = java.net.http.HttpRequest.newBuilder(
          java.net.URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/anything"));
      headers.forEach(r::header);
      try {
        java.net.http.HttpResponse<String> response = java.net.http.HttpClient.newHttpClient()
            .send(r.POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() >= 400) {
          throw new com.controlresell.sdk.generated.ApiException(response.statusCode(), "x", response.headers(), response.body());
        }
        return response.body();
      } catch (IOException | InterruptedException e) {
        throw new com.controlresell.sdk.generated.ApiException(e);
      }
    });
    assertEquals(3, keys.size());
    assertTrue(keys.get(0) != null && keys.stream().allMatch(k -> k.equals(keys.get(0))), keys.toString());
  }

  @Test
  void a500IsNotRetried() throws Exception {
    ControlResell sdk = client(n -> new Reply(500, envelope("internal_error")));
    assertThrows(ControlResellError.Server.class, () -> sdk.me().get());
    assertEquals(1, exchanges.size());
  }

  @Test
  void aGetIsNotGivenAnIdempotencyKey() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, ME));
    sdk.me().get();
    assertNull(keys.get(0));
  }

  @Test
  void listAllReadsEveryPageWithTheSameFilters() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[" + item(1, "WOMEN") + "],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[" + item(2, "WOMEN") + "],\"nextCursor\":null}"));
    List<Long> ids = new ArrayList<>();
    for (Item it : sdk.items().listAll(null, false, null)) ids.add(it.getId());
    assertEquals(List.of(1L, 2L), ids);
    assertTrue(queries.get(0).contains("sold=false") && !queries.get(0).contains("cursor"), queries.get(0));
    assertTrue(queries.get(1).contains("sold=false") && queries.get(1).contains("cursor=c2"), queries.get(1));
  }

  @Test
  void anAmountKeepsItsDecimalStringAndAnUnknownValueIsTolerated() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, item(9007199254740993L, "A_NEW_VALUE")));
    Item it = sdk.items().get(9007199254740993L);
    assertEquals(9007199254740993L, it.getId());
    assertEquals("12.50", it.getEstimatedPrice().getAmount());
    assertEquals("A_NEW_VALUE", it.getSex());
    assertNull(it.getPurchasePrice());
  }

  @Test
  void onlyTheConflictIdempotencyInProgressIsRetried() throws Exception {
    ControlResell sdk = client(n -> new Reply(409, envelope("idempotency_key_reused")));
    assertThrows(ControlResellError.Conflict.class, () -> sdk.me().get());
    assertEquals(1, exchanges.size(), "another 409 is not retried");
    server.stop(0);
    exchanges.clear();
    ControlResell again = client(n -> n == 1 ? new Reply(409, envelope("idempotency_in_progress")) : new Reply(200, ME));
    again.me().get();
    assertEquals(2, exchanges.size());
  }

  private static final String ACTION =
      "{\"itemId\":7,\"action\":\"PUBLISH\",\"accountIds\":[],\"scheduledAt\":\"2026-10-21T10:00:00Z\"}";
  private static final String ACCOUNT = "3f0c2a52-0b0c-4d65-9f40-2d2d3b1f4a10";

  @Test
  void publishPostsTheAccountsWithOneIdempotencyKey() throws Exception {
    ControlResell sdk = client(n -> n < 2 ? new Reply(503, envelope("idempotency_unavailable")) : new Reply(202, ACTION));
    var request = new com.controlresell.sdk.generated.model.PublishRequest()
        .accountIds(List.of(java.util.UUID.fromString(ACCOUNT)));
    assertEquals(7L, sdk.items().publish(7, request).getItemId());
    assertEquals(2, exchanges.size());
    assertEquals("/api/public/v1/items/7/publish", exchanges.get(1).getRequestURI().getPath());
    assertTrue(bodies.get(1).contains(ACCOUNT), bodies.get(1));
    assertTrue(keys.get(0) != null && keys.get(0).equals(keys.get(1)), keys.toString());
    assertEquals(1, exchanges.get(1).getRequestHeaders().get("Idempotency-Key").size(), "the key is sent once");
  }

  @Test
  void aWriteUsesTheIdempotencyKeyItIsGiven() throws Exception {
    ControlResell sdk = client(n -> new Reply(202, ACTION));
    sdk.items().republish(7, null, "my-key");
    assertEquals("/api/public/v1/items/7/republish", exchanges.get(0).getRequestURI().getPath());
    assertEquals("my-key", keys.get(0));
    assertEquals("{}", bodies.get(0), "a null request is sent as an empty object, not as the JSON null");
  }

  @Test
  void priceDropPostsToThePriceDropRoute() throws Exception {
    ControlResell sdk = client(n -> new Reply(202, ACTION));
    sdk.items().priceDrop(7, new com.controlresell.sdk.generated.model.PriceDropRequest().type("PERCENT").value("10"));
    assertEquals("/api/public/v1/items/7/price-drop", exchanges.get(0).getRequestURI().getPath());
    assertTrue(bodies.get(0).contains("\"PERCENT\""), bodies.get(0));
  }

  @Test
  void publishPriceDropAndRepublishSendScheduledAt() throws Exception {
    ControlResell sdk = client(n -> new Reply(202, ACTION));
    var at = java.time.OffsetDateTime.parse("2026-11-02T10:00:00Z");
    sdk.items().publish(7, new com.controlresell.sdk.generated.model.PublishRequest().scheduledAt(at));
    sdk.items().priceDrop(7, new com.controlresell.sdk.generated.model.PriceDropRequest().type("PERCENT").value("10").scheduledAt(at));
    sdk.items().republish(7, new com.controlresell.sdk.generated.model.RepublishRequest().scheduledAt(at));
    for (String body : bodies) {
      assertTrue(body.contains("\"scheduledAt\":\"2026-11-02T10:00:00Z\""), body);
    }
  }

  @Test
  void deleteResolvesOn204AndThrowsATypedErrorOn409() throws Exception {
    ControlResell sdk = client(n -> n == 1 ? new Reply(204, "") : new Reply(409, envelope("item_still_listed")));
    sdk.items().delete(7);
    assertEquals("DELETE", exchanges.get(0).getRequestMethod());
    ControlResellError e = assertThrows(ControlResellError.class, () -> sdk.items().delete(7));
    assertEquals("item_still_listed", e.code());
  }

  @Test
  void sendMessageAndSendOfferPostToTheConversation() throws Exception {
    String message = "{\"id\":\"" + ACCOUNT + "\",\"conversationId\":\"" + ACCOUNT
        + "\",\"author\":\"SELLER\",\"type\":\"TEXT\",\"status\":\"SENT\",\"body\":\"hi\",\"createdAt\":\"2026-10-21T10:00:00Z\"}";
    ControlResell sdk = client(n -> new Reply(201, message));
    java.util.UUID id = java.util.UUID.fromString(ACCOUNT);
    sdk.conversations().sendMessage(id, new com.controlresell.sdk.generated.model.SendMessageRequest().text("hi"));
    sdk.conversations().sendOffer(id, new com.controlresell.sdk.generated.model.SendOfferRequest()
        .price(new com.controlresell.sdk.generated.model.Money().amount("12.50").currency("EUR")));
    assertEquals("/api/public/v1/conversations/" + ACCOUNT + "/messages", exchanges.get(0).getRequestURI().getPath());
    assertEquals("/api/public/v1/conversations/" + ACCOUNT + "/offers", exchanges.get(1).getRequestURI().getPath());
    assertTrue(bodies.get(1).contains("12.50"), bodies.get(1));
  }

  @Test
  void createPostsTheItemWithAKeyAndUpdatePatchesItWithoutOne() throws Exception {
    ControlResell sdk = client(n -> new Reply(n == 1 ? 201 : 200, item(7, "WOMEN")));
    var created = sdk.items().create(new com.controlresell.sdk.generated.model.ItemCreateRequest().name("n"), "k1");
    var updated = sdk.items().update(7, new com.controlresell.sdk.generated.model.ItemUpdateRequest().name("m"));
    assertEquals(7L, created.getId());
    assertEquals(7L, updated.getId());
    assertEquals("POST", exchanges.get(0).getRequestMethod());
    assertEquals("/api/public/v1/items", exchanges.get(0).getRequestURI().getPath());
    assertEquals("k1", keys.get(0));
    assertEquals("PATCH", exchanges.get(1).getRequestMethod());
    assertEquals("/api/public/v1/items/7", exchanges.get(1).getRequestURI().getPath());
    assertTrue(bodies.get(1).contains("\"m\""), bodies.get(1));
    assertNull(keys.get(1));
  }

  @Test
  void updateSendsAnExplicitNullToClearAFieldAndOmitsAnUnsetOne() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, item(7, "WOMEN")));
    sdk.items().update(7, new com.controlresell.sdk.generated.model.ItemUpdateRequest()
        .packageSizeId(null).sellingPlaceId(12L).materialIds(List.of(3L)));
    String body = bodies.get(0);
    assertTrue(body.contains("\"packageSizeId\":null"), body);
    assertTrue(body.contains("\"sellingPlaceId\":12"), body);
    assertTrue(body.contains("\"materialIds\":[3]"), body);
    assertTrue(!body.contains("measurementLength") && !body.contains("purchasePlaceId"), body);
  }

  private static String order(String platformOrderId) {
    return "{\"id\":\"" + ACCOUNT + "\",\"accountId\":\"" + ACCOUNT + "\",\"type\":\"SALE\",\"status\":\"PAID\","
        + "\"platformOrderId\":\"" + platformOrderId + "\",\"price\":{\"amount\":\"12.50\",\"currency\":\"EUR\"},"
        + "\"prepared\":false,\"date\":\"2026-10-21T10:00:00Z\",\"items\":[]}";
  }

  @Test
  void getAndLabelsReadTheOrderAndItsLabels() throws Exception {
    ControlResell sdk = client(n -> n == 1 ? new Reply(200, order("p1")) : new Reply(200, "{\"data\":[],\"nextCursor\":null}"));
    java.util.UUID id = java.util.UUID.fromString(ACCOUNT);
    assertEquals("p1", sdk.orders().get(id).getPlatformOrderId());
    assertTrue(sdk.orders().labels(id).getData().isEmpty());
    assertEquals("/api/public/v1/orders/" + ACCOUNT, exchanges.get(0).getRequestURI().getPath());
    assertEquals("/api/public/v1/orders/" + ACCOUNT + "/labels", exchanges.get(1).getRequestURI().getPath());
  }

  @Test
  void ordersListAllFollowsTheCursorWithTheSameFilters() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[" + order("a") + "],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[" + order("b") + "],\"nextCursor\":null}"));
    List<String> ids = new ArrayList<>();
    var from = java.time.OffsetDateTime.parse("2026-10-01T00:00:00Z");
    for (var o : sdk.orders().listAll(1, "to_send", "VINTED", null, from, null)) ids.add(o.getPlatformOrderId());
    assertEquals(List.of("a", "b"), ids);
    for (String q : queries) assertTrue(q.contains("bucket=to_send") && q.contains("platform=VINTED") && q.contains("from="), q);
    assertTrue(!queries.get(0).contains("cursor") && queries.get(1).contains("cursor=c2"), queries.toString());
  }

  @Test
  void ordersListAllLabelsToShipFollowsTheCursorOnOrdersLabels() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[{\"id\":\"" + ACCOUNT + "\",\"orderId\":\"" + ACCOUNT + "\"}],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[{\"id\":\"" + ACCOUNT + "\",\"orderId\":\"" + ACCOUNT + "\"}],\"nextCursor\":null}"));
    List<String> ids = new ArrayList<>();
    for (var l : sdk.orders().listAllLabelsToShip(1)) ids.add(l.getOrderId().toString());
    assertEquals(List.of(ACCOUNT, ACCOUNT), ids);
    assertEquals("/api/public/v1/orders/labels", exchanges.get(0).getRequestURI().getPath());
    assertTrue(queries.get(1).contains("cursor=c2"), queries.toString());
  }

  @Test
  void conversationMessagesSendTheFromAndToWindow() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"data\":[],\"nextCursor\":null}"));
    java.util.UUID id = java.util.UUID.fromString(ACCOUNT);
    sdk.conversations().messages(id, null, null, java.time.OffsetDateTime.parse("2026-10-01T00:00:00Z"),
        java.time.OffsetDateTime.parse("2026-10-02T00:00:00Z"));
    assertTrue(queries.get(0).contains("from=2026-10-01") && queries.get(0).contains("to=2026-10-02"), queries.toString());
  }

  private static String customer(String firstName) {
    return "{\"id\":\"" + ACCOUNT + "\",\"firstName\":\"" + firstName + "\",\"lastName\":\"Doe\",\"email\":null,"
        + "\"address\":{\"country\":\"FR\"},\"createdAt\":\"2026-10-21T10:00:00Z\"}";
  }

  @Test
  void customersListAllFollowsTheCursorWithTheSameFilters() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[" + customer("Ann") + "],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[" + customer("Bob") + "],\"nextCursor\":null}"));
    List<String> names = new ArrayList<>();
    var from = java.time.OffsetDateTime.parse("2026-10-01T00:00:00Z");
    for (var c : sdk.customers().listAll(1, java.util.UUID.fromString(ACCOUNT), from, null)) names.add(c.getFirstName());
    assertEquals(List.of("Ann", "Bob"), names);
    assertEquals("/api/public/v1/customers", exchanges.get(0).getRequestURI().getPath());
    for (String q : queries) assertTrue(q.contains("accountId=" + ACCOUNT) && q.contains("from=2026-10-01"), q);
    assertTrue(!queries.get(0).contains("cursor") && queries.get(1).contains("cursor=c2"), queries.toString());
  }

  @Test
  void customersGetReadsOneCustomer() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, customer("Ann")));
    assertEquals("Ann", sdk.customers().get(java.util.UUID.fromString(ACCOUNT)).getFirstName());
    assertEquals("/api/public/v1/customers/" + ACCOUNT, exchanges.get(0).getRequestURI().getPath());
  }

  private static String favorite(String buyerId, String item) {
    return "{\"id\":\"" + ACCOUNT + "\",\"accountId\":\"" + ACCOUNT + "\",\"platform\":\"VINTED\",\"buyerId\":\"" + buyerId
        + "\",\"createdAt\":\"2026-10-24T00:00:00Z\",\"messageSentAt\":null,\"listingId\":\"" + ACCOUNT + "\",\"item\":" + item + "}";
  }

  private static final String FAVORITE_ITEM =
      "{\"id\":42,\"name\":\"Jacket\",\"price\":{\"amount\":\"12.50\",\"currency\":\"EUR\"},\"sold\":false}";

  @Test
  void favoritesListAllFollowsTheCursorWithTheSameFilters() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[" + favorite("b1", FAVORITE_ITEM) + "],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[" + favorite("b2", "null") + "],\"nextCursor\":null}"));
    List<String> buyers = new ArrayList<>();
    var from = java.time.OffsetDateTime.parse("2026-10-01T00:00:00Z");
    for (var f : sdk.favorites().listAll(1, java.util.UUID.fromString(ACCOUNT), 42L, from, null)) buyers.add(f.getBuyerId());
    assertEquals(List.of("b1", "b2"), buyers);
    assertEquals("/api/public/v1/favorites", exchanges.get(0).getRequestURI().getPath());
    for (String q : queries) {
      assertTrue(q.contains("accountId=" + ACCOUNT) && q.contains("itemId=42") && q.contains("from=2026-10-01"), q);
    }
    assertTrue(!queries.get(0).contains("cursor") && queries.get(1).contains("cursor=c2"), queries.toString());
  }

  @Test
  void favoritesListAllItemReadsTheFavoritesOfOneItem() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"data\":[" + favorite("b1", FAVORITE_ITEM) + "],\"nextCursor\":null}"));
    List<String> names = new ArrayList<>();
    for (var f : sdk.favorites().listAllItem(42, null, null, java.time.OffsetDateTime.parse("2026-10-02T00:00:00Z"))) {
      names.add(f.getItem().getName());
    }
    assertEquals(List.of("Jacket"), names);
    assertEquals("/api/public/v1/items/42/favorites", exchanges.get(0).getRequestURI().getPath());
    assertTrue(queries.get(0).contains("to=2026-10-02"), queries.toString());
  }

  @Test
  void conversationsListSendsTheBuyerItemAndOfferStatusFilters() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"data\":[],\"nextCursor\":null}"));
    sdk.conversations().list(null, null, null, null, null, null, "b-1", 42L, "PENDING");
    String q = queries.get(0);
    assertTrue(q.contains("buyerId=b-1") && q.contains("itemId=42") && q.contains("offerStatus=PENDING"), q);
  }

  @Test
  void catalogsBrandsAllFollowsTheCursorWithTheSameQuery() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[{\"id\":1,\"name\":\"Nike\",\"custom\":false}],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[{\"id\":2,\"name\":\"Nikon\",\"custom\":true}],\"nextCursor\":null}"));
    List<String> names = new ArrayList<>();
    for (var b : sdk.catalogs().brandsAll(null, "nik")) names.add(b.getName());
    assertEquals(List.of("Nike", "Nikon"), names);
    assertEquals("/api/public/v1/catalogs/brands", exchanges.get(0).getRequestURI().getPath());
    for (String q : queries) assertTrue(q.contains("q=nik"), q);
    assertTrue(!queries.get(0).contains("cursor") && queries.get(1).contains("cursor=c2"), queries.toString());
  }

  @Test
  void catalogsColorsSendTheCategoryAndReadTheValues() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"data\":[{\"id\":3,\"key\":\"red\",\"title\":\"Red\"}],\"nextCursor\":null}"));
    assertEquals("Red", sdk.catalogs().colors(null, null, 12L).getData().get(0).getTitle());
    assertEquals("/api/public/v1/catalogs/colors", exchanges.get(0).getRequestURI().getPath());
    assertTrue(queries.get(0).contains("categoryId=12"), queries.toString());
  }

  @Test
  void catalogsCategoryFieldsReadsTheFieldsOfOneCategory() throws Exception {
    ControlResell sdk = client(n -> new Reply(200,
        "{\"categoryId\":12,\"sizeGroupIds\":[1],\"enumFields\":[],\"textFields\":[],\"measurements\":[]}"));
    assertEquals(12L, sdk.catalogs().categoryFields(12).getCategoryId());
    assertEquals("/api/public/v1/catalogs/categories/12/fields", exchanges.get(0).getRequestURI().getPath());
  }

  private static final String ENDPOINT_ID = "0b6f3c1e-8d43-4a4c-9a55-7f1f2c3d4e5f";
  private static final String ENDPOINT = "{\"id\":\"" + ENDPOINT_ID + "\",\"url\":\"https://example.com/hook\","
      + "\"description\":null,\"eventTypes\":[\"item.sold\"],\"payloadMode\":\"light\",\"status\":\"enabled\","
      + "\"apiVersion\":\"v1\",\"createdAt\":\"2026-10-24T00:00:00Z\",\"updatedAt\":\"2026-10-24T00:00:00Z\"}";

  @Test
  void webhooksCreateEndpointPostsWithAKeyAndReturnsTheSecret() throws Exception {
    ControlResell sdk = client(n -> new Reply(201, "{\"endpoint\":" + ENDPOINT + ",\"secret\":\"whsec_abc\"}"));
    var created = sdk.webhooks().createEndpoint(new com.controlresell.sdk.generated.model.WebhookEndpointCreateRequest()
        .url("https://example.com/hook").eventTypes(List.of("item.sold")));
    assertEquals("whsec_abc", created.getSecret());
    assertEquals("POST", exchanges.get(0).getRequestMethod());
    assertEquals("/api/public/v1/webhook-endpoints", exchanges.get(0).getRequestURI().getPath());
    assertFalse(keys.get(0) == null || keys.get(0).isEmpty());
    assertTrue(bodies.get(0).contains("\"eventTypes\":[\"item.sold\"]"), bodies.get(0));
  }

  @Test
  void webhooksUpdateEndpointSendsAnExplicitNullToClearTheDescription() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, ENDPOINT));
    var request = new com.controlresell.sdk.generated.model.WebhookEndpointUpdateRequest();
    request.setDescription(null);
    sdk.webhooks().updateEndpoint(java.util.UUID.fromString(ENDPOINT_ID), request);
    assertEquals("PATCH", exchanges.get(0).getRequestMethod());
    assertTrue(bodies.get(0).contains("\"description\":null") && !bodies.get(0).contains("url"), bodies.get(0));
  }

  @Test
  void webhooksEventsAllFollowsTheCursorWithTheSameTypesAndReadsAnyData() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[{\"id\":\"0192f3c1-0000-7000-8000-000000000001\",\"type\":\"item.sold\","
            + "\"createdAt\":\"2026-10-24T00:00:00Z\",\"apiVersion\":\"v1\",\"sellerId\":7,"
            + "\"data\":{\"itemId\":42,\"source\":\"order\",\"object\":null}}],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[{\"id\":\"0192f3c1-0000-7000-8000-000000000002\",\"type\":\"order.created\","
            + "\"createdAt\":\"2026-10-24T00:01:00Z\",\"apiVersion\":\"v1\",\"sellerId\":7,"
            + "\"data\":{\"orderId\":\"o1\",\"items\":[1,2]}}],\"nextCursor\":null}"));
    List<String> types = new ArrayList<>();
    Object itemId = null;
    for (var e : sdk.webhooks().eventsAll(null, null, List.of("item.sold", "order.created"))) {
      types.add(e.getType());
      if (e.getType().equals("item.sold")) itemId = e.getData().get("itemId");
    }
    assertEquals(List.of("item.sold", "order.created"), types);
    assertEquals(42, ((Number) itemId).intValue());
    for (String q : queries) assertTrue(q.contains("type=item.sold,order.created"), q);
    assertTrue(queries.get(1).contains("cursor=c2"), queries.toString());
  }

  @Test
  void webhooksDeliveriesSendTheFiltersRetryPostsToTheDeliveryAndDeleteResolvesOn204() throws Exception {
    String delivery = "{\"id\":\"11111111-2222-3333-4444-555555555555\",\"eventId\":\"11111111-2222-3333-4444-666666666666\","
        + "\"eventType\":\"item.sold\",\"status\":\"failed\",\"attempt\":3,\"createdAt\":\"2026-10-24T00:00:00Z\","
        + "\"updatedAt\":\"2026-10-24T00:00:00Z\"}";
    ControlResell sdk = client(n -> n == 1 ? new Reply(200, "{\"data\":[" + delivery + "],\"nextCursor\":null}")
        : n == 2 ? new Reply(202, delivery) : new Reply(204, ""));
    var id = java.util.UUID.fromString(ENDPOINT_ID);
    assertEquals(3L, sdk.webhooks().deliveries(id, null, null, "failed", null).getData().get(0).getAttempt());
    sdk.webhooks().retryDelivery(id, java.util.UUID.fromString("11111111-2222-3333-4444-555555555555"));
    sdk.webhooks().deleteEndpoint(id);
    assertTrue(queries.get(0).contains("status=failed"), queries.toString());
    assertEquals("/api/public/v1/webhook-endpoints/" + ENDPOINT_ID + "/deliveries/11111111-2222-3333-4444-555555555555/retry",
        exchanges.get(1).getRequestURI().getPath());
    assertFalse(keys.get(1) == null || keys.get(1).isEmpty());
    assertEquals("DELETE", exchanges.get(2).getRequestMethod());
  }

  @Test
  void webhooksTestPostsWithAKeyAndReadsTheResult() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"success\":true,\"statusCode\":200,\"durationMs\":12,\"error\":null}"));
    var result = sdk.webhooks().test(java.util.UUID.fromString(ENDPOINT_ID));
    assertTrue(result.getSuccess());
    assertEquals("/api/public/v1/webhook-endpoints/" + ENDPOINT_ID + "/test", exchanges.get(0).getRequestURI().getPath());
    assertFalse(keys.get(0) == null || keys.get(0).isEmpty());
  }

  @Test
  void webhooksTestIsNeverReplayedAfterA5xxButIsAfterA429() throws Exception {
    for (int status : new int[] {500, 502, 503, 504}) {
      exchanges.clear();
      ControlResell sdk = client(n -> new Reply(status, "{\"error\":{\"code\":\"unavailable\",\"message\":\"m\",\"params\":{},\"requestId\":\"r\"}}"));
      assertThrows(ControlResellError.class, () -> sdk.webhooks().test(java.util.UUID.fromString(ENDPOINT_ID)));
      assertEquals(1, exchanges.size(), "status " + status + " must not be replayed");
      server.stop(0);
    }
    exchanges.clear();
    ControlResell busy = client(n -> n == 1
        ? new Reply(429, "{\"error\":{\"code\":\"webhook_endpoint_busy\",\"message\":\"m\",\"params\":{},\"requestId\":\"r\"}}", "Retry-After", "0")
        : new Reply(200, "{\"success\":true,\"statusCode\":200,\"durationMs\":12,\"error\":null}"));
    assertTrue(busy.webhooks().test(java.util.UUID.fromString(ENDPOINT_ID)).getSuccess());
    assertEquals(2, exchanges.size());
    server.stop(0);
    exchanges.clear();
    ControlResell other = client(n -> n == 1
        ? new Reply(503, "{\"error\":{\"code\":\"unavailable\",\"message\":\"m\",\"params\":{},\"requestId\":\"r\"}}")
        : new Reply(200, ME));
    other.me().get();
    assertEquals(2, exchanges.size(), "other calls keep the retry on 503");
  }

  @Test
  void webhooksTestIsNotReplayedAfterALostConnection() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    java.util.concurrent.atomic.AtomicInteger hits = new java.util.concurrent.atomic.AtomicInteger();
    server.createContext("/", exchange -> {
      hits.incrementAndGet();
      exchange.close();
    });
    server.start();
    ControlResell sdk = ControlResell.builder()
        .apiKey(KEY)
        .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
        .retry(new RetryPolicy(2, Duration.ofMillis(1), Duration.ofMillis(5)))
        .build();
    assertThrows(ControlResellError.Connection.class, () -> sdk.webhooks().test(java.util.UUID.fromString(ENDPOINT_ID)));
    assertEquals(1, hits.get());
  }

  @Test
  void filesRegisterGetAndUploadSendTheBytesWithoutTheApiKeyAndRetryThePut() throws Exception {
    String id = "3f0c2a52-0b0c-4d65-9f40-2d2d3b1f4a10";
    ControlResell sdk = client(n -> {
      String path = exchanges.get(n - 1).getRequestURI().getPath();
      if (path.equals("/api/public/v1/files")) {
        return new Reply(201, "{\"id\":\"" + id + "\",\"uploadUrl\":\"http://127.0.0.1:" + server.getAddress().getPort() + "/put\",\"unknownField\":1}");
      }
      if (path.equals("/put")) return exchanges.stream().filter(e -> e.getRequestURI().getPath().equals("/put")).count() == 1 ? new Reply(503, "") : new Reply(200, "");
      return new Reply(200, "{\"id\":\"" + id + "\",\"status\":\"CONFIRMED\",\"url\":\"https://s3.test/get\",\"createdAt\":\"2026-10-28T10:00:00Z\"}");
    });
    var upload = sdk.files().upload("abc".getBytes(StandardCharsets.UTF_8), "a.jpg", "image/jpeg");
    assertEquals(id, upload.getId().toString());
    assertEquals("/api/public/v1/files", exchanges.get(0).getRequestURI().getPath());
    assertTrue(bodies.get(0).contains("\"size\":3") && bodies.get(0).contains("\"filename\":\"a.jpg\""), bodies.get(0));
    assertTrue(keys.get(0) != null);
    assertEquals(3, exchanges.size(), "register, then the PUT and its retry");
    assertEquals("PUT", exchanges.get(2).getRequestMethod());
    assertEquals("abc", bodies.get(2));
    assertEquals("image/jpeg", exchanges.get(2).getRequestHeaders().getFirst("Content-Type"));
    assertNull(authorizations.get(2), "no API key on the signed PUT");
    assertEquals("CONFIRMED", sdk.files().get(upload.getId()).getStatus());
  }

  @Test
  void filesUploadThrowsATypedErrorWhenThePutIsRefused() throws Exception {
    String id = "3f0c2a52-0b0c-4d65-9f40-2d2d3b1f4a10";
    ControlResell sdk = client(n -> n == 1
        ? new Reply(201, "{\"id\":\"" + id + "\",\"uploadUrl\":\"http://127.0.0.1:" + server.getAddress().getPort() + "/put\"}")
        : new Reply(403, ""));
    assertThrows(ControlResellError.PermissionDenied.class, () -> sdk.files().upload(new byte[] {1}, "a.jpg", "image/jpeg"));
  }

  private static final String UID = "3f0c2a52-0b0c-4d65-9f40-2d2d3b1f4a10";

  @Test
  void theNewPaginatedListsFollowTheCursorWithTheSameFilters() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[{\"id\":\"e1\"}],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[{\"id\":\"e2\"}],\"nextCursor\":null}"));
    int count = 0;
    for (var event : sdk.activity().listAll(10, null, null, List.of("message", "order"), null)) count++;
    assertEquals(2, count);
    assertTrue(queries.get(0).contains("limit=10"), queries.get(0));
    assertTrue(queries.get(1).contains("cursor=c2") && queries.get(1).contains("limit=10"), queries.get(1));
    assertEquals("/api/public/v1/activity", exchanges.get(0).getRequestURI().getPath());
  }

  @Test
  void savedFiltersListAllCreateUpdateAndDelete() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[{\"id\":\"" + UID + "\"}],\"nextCursor\":\"c2\"}")
        : n == 2 ? new Reply(200, "{\"data\":[],\"nextCursor\":null}")
        : n == 5 ? new Reply(204, "")
        : new Reply(n == 3 ? 201 : 200, "{\"id\":\"" + UID + "\"}"));
    int count = 0;
    for (var filter : sdk.savedFilters().listAll(null)) count++;
    assertEquals(1, count);
    sdk.savedFilters().create(new com.controlresell.sdk.generated.model.SavedFilterCreateRequest());
    sdk.savedFilters().update(java.util.UUID.fromString(UID), new com.controlresell.sdk.generated.model.SavedFilterUpdateRequest());
    sdk.savedFilters().delete(java.util.UUID.fromString(UID));
    assertEquals("POST", exchanges.get(2).getRequestMethod());
    assertTrue(keys.get(2) != null, "a POST carries an Idempotency-Key");
    assertEquals("PUT", exchanges.get(3).getRequestMethod());
    assertEquals("/api/public/v1/saved-filters/" + UID, exchanges.get(3).getRequestURI().getPath());
    assertEquals("DELETE", exchanges.get(4).getRequestMethod());
  }

  @Test
  void aiPhotosListAllSendsTheRequiredItemIdWithEveryPage() throws Exception {
    ControlResell sdk = client(n -> n == 1
        ? new Reply(200, "{\"data\":[{\"id\":\"" + UID + "\"}],\"nextCursor\":\"c2\"}")
        : new Reply(200, "{\"data\":[],\"nextCursor\":null}"));
    int count = 0;
    for (var photo : sdk.aiPhotos().listAll(42, 10)) count++;
    assertEquals(1, count);
    assertEquals("/api/public/v1/ai-photos", exchanges.get(0).getRequestURI().getPath());
    assertTrue(queries.get(0).contains("itemId=42"), queries.get(0));
    assertTrue(queries.get(1).contains("itemId=42") && queries.get(1).contains("cursor=c2"), queries.get(1));
  }

  @Test
  void aWriteOfTheNewRoutesKeepsTheSameIdempotencyKeyAcrossItsRetries() throws Exception {
    ControlResell sdk = client(n -> n == 1 ? new Reply(503, "") : new Reply(200, "{\"id\":\"" + UID + "\"}"));
    sdk.aiPhotos().keep(java.util.UUID.fromString(UID));
    assertEquals(2, exchanges.size());
    assertEquals("/api/public/v1/ai-photos/" + UID + "/keep", exchanges.get(0).getRequestURI().getPath());
    assertTrue(keys.get(0) != null);
    assertEquals(keys.get(0), keys.get(1));
    sdk.orders().makeInvoice(java.util.UUID.fromString(UID), "my-key");
    assertEquals("my-key", keys.get(2));
    assertEquals("/api/public/v1/orders/" + UID + "/invoice", exchanges.get(2).getRequestURI().getPath());
  }

  @Test
  void theNewItemRoutesUseTheirVerbAndPath() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"id\":\"" + UID + "\",\"data\":[],\"nextCursor\":null}"));
    sdk.items().analyze(42, new com.controlresell.sdk.generated.model.ItemAnalysisRequest());
    sdk.items().analysis(42);
    sdk.items().priceEstimation(42);
    sdk.items().history(42, 5, null);
    sdk.items().updatePlatformListing(42, "vinted", new com.controlresell.sdk.generated.model.PlatformListingUpdateRequest());
    sdk.items().deleteListing(42, java.util.UUID.fromString(UID));
    sdk.items().applyPurchasePrices(new com.controlresell.sdk.generated.model.PurchasePriceApplicationRequest(), "k");
    String[] expected = {"POST /api/public/v1/items/42/analysis", "GET /api/public/v1/items/42/analysis",
        "GET /api/public/v1/items/42/price-estimation", "GET /api/public/v1/items/42/history",
        "PATCH /api/public/v1/items/42/platform-listings/vinted", "DELETE /api/public/v1/items/42/listings/" + UID,
        "POST /api/public/v1/items/purchase-prices/apply"};
    for (int i = 0; i < expected.length; i++) {
      assertEquals(expected[i], exchanges.get(i).getRequestMethod() + " " + exchanges.get(i).getRequestURI().getPath());
    }
    assertEquals("k", keys.get(6));
  }

  @Test
  void theNewSellerRoutesUseTheirVerbAndPath() throws Exception {
    ControlResell sdk = client(n -> new Reply(200, "{\"id\":\"" + UID + "\"}"));
    var id = java.util.UUID.fromString(UID);
    sdk.me().subscription();
    sdk.me().pauseSubscription(new com.controlresell.sdk.generated.model.SubscriptionPauseRequest());
    sdk.me().resumeSubscription();
    sdk.me().goals();
    sdk.notifications().settings();
    sdk.accounts().closetPromotion(id);
    sdk.conversations().answerOffer(id, id, new com.controlresell.sdk.generated.model.AnswerOfferRequest());
    sdk.conversations().shippingExtension(id);
    sdk.orders().labelSettings();
    sdk.files().importFromUrl("https://example.com/a.jpg");
    String[] expected = {"GET /api/public/v1/subscription", "PUT /api/public/v1/subscription/pause",
        "DELETE /api/public/v1/subscription/pause", "GET /api/public/v1/goals", "GET /api/public/v1/notifications/settings",
        "GET /api/public/v1/accounts/" + UID + "/closet-promotion",
        "PUT /api/public/v1/conversations/" + UID + "/offers/" + UID,
        "GET /api/public/v1/conversations/" + UID + "/shipping-extension", "GET /api/public/v1/orders/label-settings",
        "POST /api/public/v1/files/import"};
    for (int i = 0; i < expected.length; i++) {
      assertEquals(expected[i], exchanges.get(i).getRequestMethod() + " " + exchanges.get(i).getRequestURI().getPath());
    }
    assertTrue(bodies.get(9).contains("https://example.com/a.jpg"), bodies.get(9));
    assertTrue(keys.get(9) != null);
  }

  @Test
  void aDeleteOfTheNewRoutesTakesNoBodyAndATypedErrorComesBack() throws Exception {
    ControlResell sdk = client(n -> n == 1 ? new Reply(204, "") : new Reply(409, envelope("account_locked")));
    var id = java.util.UUID.fromString(UID);
    sdk.accounts().unlock(id);
    assertEquals("DELETE", exchanges.get(0).getRequestMethod());
    assertEquals("/api/public/v1/accounts/" + UID + "/lock", exchanges.get(0).getRequestURI().getPath());
    assertThrows(ControlResellError.Conflict.class, () -> sdk.accounts().liftRestriction(id));
  }
}
