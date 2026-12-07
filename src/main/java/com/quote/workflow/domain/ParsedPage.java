package com.quote.workflow.domain;

import java.util.List;

public record ParsedPage(
        int pageNo,
        String text,
        List<String> lines) {

    public ParsedPage(int pageNo, String text) {
        this(pageNo, text, text == null || text.isEmpty() ? List.of() : List.of(text.split("\\R")));
    }
}
