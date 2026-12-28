package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.net.Protocol;

import java.util.List;

/** What an action did, with one line of text for each thing the player should know. */
public record FlowResult(Protocol.Result result, List<String> lines) {
    static FlowResult of(Protocol.Result result, String line) {
        return new FlowResult(result, List.of(line));
    }

    static FlowResult refused(String line) {
        return of(Protocol.Result.REFUSED, line);
    }

    /** The result of a batch, from how many of its stacks went through and whether one is still open. */
    static FlowResult ofBatch(int done, int asked, boolean unresolved, List<String> lines) {
        Protocol.Result result;
        if (done == asked) {
            result = Protocol.Result.OK;
        } else if (done > 0) {
            result = Protocol.Result.PARTIAL;
        } else {
            result = unresolved ? Protocol.Result.UNRESOLVED : Protocol.Result.REFUSED;
        }
        return new FlowResult(result, List.copyOf(lines));
    }
}
