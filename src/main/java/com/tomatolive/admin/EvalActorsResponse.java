package com.tomatolive.admin;

import java.util.List;

/**
 * Exact evaluation actors response structure.
 */
public record EvalActorsResponse(
        List<EvalRider> riders,
        List<EvalActor> restaurants,
        List<EvalActor> customers
) {
    public record EvalRider(String id, String token, int capacity) {
    }

    public record EvalActor(String id, String token) {
    }
}
