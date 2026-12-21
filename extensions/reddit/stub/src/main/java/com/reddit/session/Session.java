package com.reddit.session;

@SuppressWarnings("unused")
public interface Session {
    String getToken();

    boolean isTokenInvalid();
}
