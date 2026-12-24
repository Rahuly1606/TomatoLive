package live.tomato.support;

import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

enum ToolProtocol {
    OPENAI("https://api.openai.com/v1/responses") {
        @Override Map<String,Object> payload(String model,String question) {
            var schema=Map.of("type","object","properties",Map.of(),"required",List.of(),"additionalProperties",false);
            var tools=NAMES.stream().map(name->Map.of("type","function","name",name,
                "description",description(name),"parameters",schema,"strict",true)).toList();
            return Map.of("model",model,"store",false,"input",question,"tools",tools,
                "tool_choice","required","parallel_tool_calls",false);
        }

        @Override String tool(JsonNode result) {
            for(var output:result.path("output")) {
                String name=output.path("name").asText();
                if("function_call".equals(output.path("type").asText()) && NAMES.contains(name)) return name;
            }
            return null;
        }
    },
    GROQ("https://api.groq.com/openai/v1/chat/completions") {
        @Override Map<String,Object> payload(String model,String question) {
            var functions=NAMES.stream().map(name->Map.of("type","function","function",
                Map.of("name",name,"description",description(name),
                    "parameters",Map.of("type","object","properties",Map.of())))).toList();
            return Map.of("model",model,"messages",List.of(
                Map.of("role","system","content","Call exactly one matching lookup tool with no arguments. Never answer directly."),
                Map.of("role","user","content",question)),
                "tools",functions,"tool_choice","required","reasoning_effort","low");
        }

        @Override String tool(JsonNode result) {
            var call=result.at("/choices/0/message/tool_calls/0");
            String name=call.at("/function/name").asText();
            return "function".equals(call.path("type").asText()) && NAMES.contains(name)?name:null;
        }
    };

    final String endpoint;
    private static final List<String> NAMES=List.of("order_status","rider_status","rider_location","eta","delay","payment");

    ToolProtocol(String endpoint) { this.endpoint=endpoint; }
    abstract Map<String,Object> payload(String model,String question);
    abstract String tool(JsonNode result);

    private static String description(String name) {
        return switch(name) {
            case "rider_status" -> "Whether a rider accepted the delivery, is assigned or is online.";
            case "rider_location" -> "Most recent rider coordinates and GPS time.";
            case "payment" -> "Payment confirmation or payment failure.";
            case "eta" -> "Arrival time or minutes remaining.";
            case "delay" -> "Why the order is late or still awaiting assignment.";
            default -> "General order progress, pickup and delivery stage. For rider acceptance use rider_status.";
        };
    }
}
