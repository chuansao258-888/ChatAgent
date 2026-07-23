package com.yulong.chatagent.intent.application;

public record RecentVisibleTurn(String role, String text) {
    public RecentVisibleTurn {
        role = role == null ? "" : role;
        text = text == null ? "" : text;
    }
}
