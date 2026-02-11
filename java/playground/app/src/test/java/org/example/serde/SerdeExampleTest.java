package org.example.serde;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SerdeExampleTest {
    @Test
    void testSerde() throws JsonProcessingException {
        var people = new SerdeExample.People("benny", 10, "engineer");
        assertEquals("""
            {"name":"benny","age":10,"user_job":"engineer"}""", toJson(people));

        assertEquals(people, fromJsonStringToPeople(toJson(people)));
    }

    private SerdeExample.People fromJsonStringToPeople(String json) throws JsonProcessingException {
        var mapper = new ObjectMapper();
        return mapper.readValue(json, SerdeExample.People.class);
    }

    private String toJson(SerdeExample.People people) throws JsonProcessingException {
        var mapper = new ObjectMapper();
        return mapper.writer().writeValueAsString(people);
    }
}