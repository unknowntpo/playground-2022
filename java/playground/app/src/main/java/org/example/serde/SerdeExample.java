package org.example.serde;

import com.fasterxml.jackson.annotation.JsonProperty;

public class SerdeExample {
    public record People(String name, Integer age, @JsonProperty("user_job") String job) {
    }
}
