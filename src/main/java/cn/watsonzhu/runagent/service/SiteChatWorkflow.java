package cn.watsonzhu.runagent.service;

import java.util.EnumSet;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.RunnableConfig;
import org.bsc.langgraph4j.StateGraph;
import org.bsc.langgraph4j.action.AsyncNodeActionWithConfig;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channels;

import static org.bsc.langgraph4j.action.AsyncEdgeAction.edge_async;

/** The graph stores only a next action. Evidence, streams and credentials never enter graph state. */
public final class SiteChatWorkflow {
    public enum Action { ROUTE, RACE, LOCAL, CITE, SEARCH, ANSWER, DONE }

    public interface Turn {
        void checkActive() throws TimeoutException;
        Action route();
        Action race();
        Action local() throws TimeoutException;
        Action cite();
        Action search();
        Action answer();
        void assessTraining();
    }

    private static final String NEXT = "next";
    private static final String SESSION = "site-turn";
    private static final CompiledGraph<AgentState> VISITOR = compile();

    private SiteChatWorkflow() {}

    private static CompiledGraph<AgentState> compile() {
        try {
            var graph = new StateGraph<>(Map.of(NEXT, Channels.<String>base((previous, next) -> next)), AgentState::new);
            var destinations = new java.util.HashMap<String, String>();
            for (var action : Action.values()) {
                if (action == Action.DONE) continue;
                destinations.put(action.name(), action.name());
                graph.addNode(action.name(), AsyncNodeActionWithConfig.node_async((state, config) -> {
                    var loop = (Loop) config.metadata(SESSION).orElseThrow();
                    return Map.of(NEXT, loop.advance(action).name());
                }));
            }
            // Each observation determines the next tool. All edges return to the same bounded planner.
            graph.addNode("plan", AsyncNodeActionWithConfig.node_async((state, config) ->
                    Map.of(NEXT, state.<String>value(NEXT).orElseThrow())));
            for (var tool : destinations.values()) graph.addEdge(tool, "plan");
            destinations.put(Action.DONE.name(), StateGraph.END);
            return graph.addEdge(StateGraph.START, "plan")
                    .addConditionalEdges("plan", edge_async(state -> state.<String>value(NEXT).orElseThrow()), destinations)
                    .compile();
        } catch (GraphStateException failure) {
            throw new IllegalStateException("Site workflow configuration failed", failure);
        }
    }

    public static void visitor(Turn turn) throws TimeoutException {
        var loop = new Loop(turn);
        try {
            // 图可跨请求复用。每次调用单独传入执行对象，避免把流、凭据和证据写进可遍历的图状态。
            VISITOR.invoke(Map.of(NEXT, Action.ROUTE.name()), RunnableConfig.builder().addMetadata(SESSION, loop).build())
                    .orElseThrow();
        } catch (RuntimeException wrapper) {
            if (loop.failure instanceof TimeoutException timeout) throw timeout;
            if (loop.failure instanceof RuntimeException failure) throw failure;
            throw wrapper;
        }
    }

    /** The owner supervisor may delegate to the private analyst. Its report stays outside the coach prompt. */
    public static void owner(Turn turn) throws TimeoutException {
        var loop = new Loop(turn);
        var next = Action.ROUTE;
        while (next != Action.DONE) {
            // 只有进入本地取证的站主请求才检查是否需要训练基线。已经结束的纯统计分支不会再查一次。
            if (next == Action.LOCAL) {
                turn.checkActive();
                turn.assessTraining();
            }
            next = loop.advance(next);
        }
    }

    private static final class Loop {
        private final Turn turn;
        private final EnumSet<Action> attempted = EnumSet.noneOf(Action.class);
        private Exception failure;

        private Loop(Turn turn) { this.turn = turn; }

        Action advance(Action action) throws TimeoutException {
            try {
                turn.checkActive();
                // plan 可以反复调度，业务动作每种只允许一次。两个分支相互回跳时，在重复调用工具前终止。
                if (!attempted.add(action)) throw new IllegalStateException("Repeated site action");
                return switch (action) {
                    case ROUTE -> turn.route();
                    case RACE -> turn.race();
                    case LOCAL -> turn.local();
                    case CITE -> turn.cite();
                    case SEARCH -> turn.search();
                    case ANSWER -> turn.answer();
                    case DONE -> throw new IllegalStateException("Site turn already finished");
                };
            } catch (RuntimeException | TimeoutException exception) {
                failure = exception;
                throw exception;
            }
        }
    }
}
