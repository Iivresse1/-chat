package com.iivresse.chat.messenger;

record WebsiteSession(String userId, String username) {
    static final String REQUEST_ATTRIBUTE = "messenger.websiteSession";
}
