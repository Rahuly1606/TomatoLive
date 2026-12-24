package live.tomato.support;
import java.net.http.*;
import java.util.UUID;
import tools.jackson.databind.ObjectMapper;
import live.tomato.common.Actor;
import live.tomato.tracking.TrackingService;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.http.HttpStatus.NOT_FOUND;

class SupportControllerTest {
    final HttpClient client=mock(HttpClient.class);
    final TrackingService tracking=mock(TrackingService.class);
    final ProviderBudget budget=mock(ProviderBudget.class);
    final SupportController support=controller("local-test","");

    private SupportController controller(String openAi,String groq) {
        return new SupportController(tracking,new ToolSelector(new ObjectMapper(),client,budget,
            openAi,"test-model",groq,"groq-model"));
    }
    @org.junit.jupiter.api.BeforeEach void allowCalls() { when(budget.reserve(customer)).thenReturn(true); }
    final UUID customer=UUID.randomUUID(), order=UUID.randomUUID();
    final Jwt jwt=Jwt.withTokenValue("test").header("alg","HS256").subject(customer.toString()).claim("scope","CUSTOMER").build();
    final SupportController.Question question=new SupportController.Question(order,"How much time remains?");
    void snapshot(Integer eta) {
        when(tracking.snapshot(new Actor(customer,"CUSTOMER"),order)).thenReturn(
            new TrackingService.Snapshot(order,"READY",null,null,null,eta,"SUCCEEDED","Awaiting assignment"));
    }
    @SuppressWarnings("unchecked")
    HttpResponse<String> response(int status,String body) {
        HttpResponse<String> response=mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        return response;
    }
    void provider(int status,String body) throws Exception {
        var response=response(status,body);
        when(client.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any())).thenReturn(response);
    }
    @Test void requiredQuestionsConstrainBothProvidersAndRejectMisdirectedCalls() throws Exception {
        var expected=java.util.Map.of("Where is my order?","order_status","Why is it late?","delay",
            "Why is my order delayed?","delay","Where is my rider?","rider_location","What is my payment status?","payment");
        for(var protocol:ToolProtocol.values()) {
            expected.forEach((question,tool)->{
                var payload=protocol.payload("test",ToolSelector.intent(question));
                var tools=new ObjectMapper().valueToTree(payload).path("tools");
                assertThat(tools.size()).isOne();
                assertThat(tools.at(protocol==ToolProtocol.GROQ?"/0/function/name":"/0/name").asText()).isEqualTo(tool);
            });
        }
        when(tracking.snapshot(any(),any())).thenReturn(new TrackingService.Snapshot(
            order,"DELIVERED",UUID.randomUUID(),null,null,0,"SUCCEEDED","Order closed"));
        provider(200,"""
            {"choices":[{"message":{"tool_calls":[{"type":"function","function":{"name":"rider_location"}}]}}]}
            """);
        var answer=controller("","test").ask(jwt,new SupportController.Question(order,"Where is my order?"));
        assertThat(answer.tool()).isEqualTo("order_status");
        assertThat(answer.fallback()).isTrue();
        assertThat(answer.answer()).contains("DELIVERED").doesNotContain("coordinates");
        snapshot(8);
        var delay=controller("","").ask(jwt,new SupportController.Question(order,"Why is it late?"));
        assertThat(delay.tool()).isEqualTo("delay");
        assertThat(delay.answer()).contains("Awaiting assignment");
    }

    private static final String BAD_CALL="""
        {"error":{"code":"tool_use_failed","type":"invalid_request_error","message":"private detail"}}
        """;

    @Test void groqForcesOnlyUnambiguousLookupsAndDisallowsArguments() {
        var json=new ObjectMapper();
        var delay=json.valueToTree(ToolProtocol.GROQ.payload("test","why order late"));
        assertThat(delay.at("/tool_choice/type").asText()).isEqualTo("function");
        assertThat(delay.at("/tool_choice/function/name").asText()).isEqualTo("delay");
        var schema=delay.at("/tools/0/function/parameters");
        assertThat(schema.path("properties").isObject()).isTrue();
        assertThat(schema.path("additionalProperties").asBoolean(true)).isFalse();
        assertThat(schema.path("required").isArray()).isTrue();
        assertThat(ToolProtocol.GROQ.payload("test","time").get("tool_choice")).isEqualTo("required");
        assertThat(ToolProtocol.OPENAI.payload("test","why late").get("tool_choice")).isEqualTo("required");
    }

    @Test void groqRetriesRejectedToolOnceWithFreshBudgetAndOriginalFacts() throws Exception {
        snapshot(7);
        var rejected=response(400,BAD_CALL);
        var ok=response(200,"""
            {"choices":[{"message":{"tool_calls":[{"type":"function","function":{"name":"delay","arguments":"{}"}}]}}]}
            """);
        when(client.send(any(HttpRequest.class),org.mockito.ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
            .thenReturn(rejected).thenReturn(ok);
        var answer=controller("","test").ask(jwt,new SupportController.Question(order,"Why is my order late?"));
        assertThat(answer.provider()).isEqualTo("groq");
        assertThat(answer.fallback()).isFalse();
        assertThat(answer.answer()).isEqualTo("Awaiting assignment.");
        verify(budget,times(2)).reserve(customer);
        verify(tracking).snapshot(any(),any());
        verify(client,times(2)).send(any(HttpRequest.class),any());
    }

    @Test void repeatedFailureStopsAtTwoAndKeepsGroundedAnswer() throws Exception {
        snapshot(7);
        provider(400,BAD_CALL);
        var answer=controller("","test").ask(jwt,new SupportController.Question(order,"Why is it late?"));
        assertThat(answer.fallback_reason()).isEqualTo("request_rejected");
        assertThat(answer.answer()).isEqualTo("Awaiting assignment.");
        assertThat(answer.toString()).doesNotContain("private detail");
        verify(client,times(2)).send(any(HttpRequest.class),any());
    }

    @Test void retryCannotBypassBudget() throws Exception {
        snapshot(7);
        provider(400,BAD_CALL);
        when(budget.reserve(customer)).thenReturn(true,false);
        var answer=controller("","test").ask(jwt,question);
        assertThat(answer.fallback_reason()).isEqualTo("rate_limited");
        verify(client).send(any(HttpRequest.class),any());
    }

    @Test void otherBadRequestsAndOpenAiAreNeverRetried() throws Exception {
        snapshot(7);
        provider(400,BAD_CALL);
        assertThat(support.ask(jwt,question).fallback_reason()).isEqualTo("request_rejected");
        for(String body:java.util.List.of("invalid json","{\"error\":{\"code\":\"bad_model\"}}")) {
            provider(400,body);
            assertThat(controller("","test").ask(jwt,question).fallback_reason()).isEqualTo("request_rejected");
        }
        verify(client,times(3)).send(any(HttpRequest.class),any());
    }

    @Test void closedDeliveriesDoNotReportLiveAvailability() {
        when(budget.reserve(customer)).thenReturn(false);
        when(tracking.snapshot(any(),any())).thenReturn(new TrackingService.Snapshot(
            order,"DELIVERED",UUID.randomUUID(),null,null,0,"SUCCEEDED","Order closed"));
        var answer=support.ask(jwt,new SupportController.Question(order,"Is the rider online?"));
        assertThat(answer.answer()).contains("closed").doesNotContain("offline","unavailable");
    }
    @Test void modelSelectsToolButCannotSupplyDeliveryFacts() throws Exception {
        snapshot(12);
        provider(200,"{\"output\":[{\"type\":\"function_call\",\"name\":\"eta\",\"arguments\":\"{}\"},{\"type\":\"message\",\"text\":\"999 minutes\"}]}");
        var answer=support.ask(jwt,question);
        assertThat(answer.tool()).isEqualTo("eta");
        assertThat(answer.answer()).contains("12 minutes").doesNotContain("999");
    }
    @Test void providerOnlyReceivesIntentVocabulary() {
        assertThat(ToolSelector.intent("Where is my rider? Alex 123 Example Lane, alex@example.test "+order))
            .isEqualTo("where rider");
        snapshot(12);
        assertThat(support.ask(jwt,new SupportController.Question(order,"123 Example Lane")).fallback()).isTrue();
        verifyNoInteractions(client);
    }
    @Test void exhaustedBudgetFallsBackWithoutProviderCall() {
        snapshot(10);
        when(budget.reserve(customer)).thenReturn(false);
        var result=support.ask(jwt,question);
        assertThat(result.fallback_reason()).isEqualTo("rate_limited");
        assertThat(result.answer()).contains("10 minutes");
        verifyNoInteractions(client);
    }
    @Test void groqSelectsOnlyAllowedToolsAndNeverSuppliesFacts() throws Exception {
        var support=controller("local-test","test");
        snapshot(12);
        provider(200,"""
            {"choices":[{"message":{"content":"999","tool_calls":[{"type":"function","function":{"name":"eta"}}]}}]}
            """);
        var result=support.ask(jwt,question);
        assertThat(result.provider()).isEqualTo("groq");
        assertThat(result.answer()).contains("12 minutes").doesNotContain("999");
        provider(200,"""
            {"choices":[{"message":{"tool_calls":[{"type":"function","function":{"name":"modify_order"}}]}}]}
            """);
        assertThat(support.ask(jwt,question).fallback()).isTrue();
    }
    @Test void missingProviderStillAnswersPaymentFromAuthorizedFacts() {
        snapshot(12);
        var local=controller("","");
        var answer=local.ask(jwt,new SupportController.Question(order,"Was my payment received?"));
        assertThat(answer.provider()).isEqualTo("local");
        assertThat(answer.fallback()).isTrue();
        assertThat(answer.answer()).contains("SUCCEEDED");
        verifyNoInteractions(client);
    }
    @Test void rejectedGroqCredentialGivesSafeFallback() throws Exception {
        snapshot(12);
        var support=controller("local-test","test");
        provider(401,"private error detail");
        var result=support.ask(jwt,question);
        assertThat(result.fallback_reason()).isEqualTo("authentication_failed");
        assertThat(result.toString()).doesNotContain("private error detail");
    }
    @Test void invalidProviderJsonFallsBackToAuthorizedFacts() throws Exception {
        snapshot(null);
        provider(200,"not json");
        var answer=support.ask(jwt,question);
        assertThat(answer.fallback()).isTrue();
        assertThat(answer.answer()).contains("READY","ETA is unavailable");
    }
    @Test void outageUsesOnlyKnownFacts() throws Exception {
        snapshot(null);
        provider(503,"{}");
        var answer=support.ask(jwt,question);
        assertThat(answer.fallback()).isTrue();
        assertThat(answer.answer()).contains("READY","ETA is unavailable");
    }
    @Test void exhaustedCreditsSuppressRepeatedRequestsButRefreshLocalFacts() throws Exception {
        snapshot(12);
        provider(429,"{\"error\":{\"code\":\"credit_balance_exhausted\",\"type\":\"insufficient_quota\"}}");
        assertThat(support.ask(jwt,question).fallback()).isTrue();
        snapshot(8);
        assertThat(support.ask(jwt,question).answer()).contains("8 minutes");
        verify(client,times(1)).send(any(HttpRequest.class),any());
    }
    @Test void inaccessibleOrderNeverReachesProvider() {
        when(tracking.snapshot(new Actor(customer,"CUSTOMER"),order)).thenThrow(new ResponseStatusException(NOT_FOUND,"Unknown order"));
        assertThatThrownBy(()->support.ask(jwt,question)).hasMessageContaining("404");
        verifyNoInteractions(client);
    }
}
