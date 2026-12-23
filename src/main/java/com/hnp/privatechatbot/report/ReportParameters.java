package com.hnp.privatechatbot.report;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;

/** Stores the parameter definitions of a report as JSON. */
public final class ReportParameters {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<ReportParameter>> LIST = new TypeReference<>() {};

    private ReportParameters() {
    }

    /**
     * @throws IllegalArgumentException when the text is not a list of parameter definitions
     */
    public static List<ReportParameter> fromJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return List.copyOf(JSON.readValue(json, LIST));
        } catch (JsonProcessingException | NullPointerException ex) {
            throw new IllegalArgumentException("تعریف پارامترها خوانده نشد.");
        }
    }

    public static String toJson(List<ReportParameter> parameters) {
        try {
            return JSON.writeValueAsString(parameters);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Report parameters cannot be serialized", ex);
        }
    }
}
