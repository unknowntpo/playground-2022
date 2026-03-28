package io.example;

import com.fasterxml.jackson.annotation.JsonProperty;

public class ClickEvent {
    @JsonProperty("ad_id")
    public String adId;
    public int count;
}
