package org.example.kstream;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

public enum Department {
    ENGINEERING("engineering"),
    SALES("sales");

    private final String department;

    Department(String department) {
        this.department = department;
    }

    @JsonValue
    public String getDepartment() {
        return department;
    }

    @JsonCreator
    public static Department fromString(String value) {
        for (Department d : values()) {
            if (d.department.equals(value)) {
                return d;
            }
        }
        throw new IllegalArgumentException("Unknown department: " + value);
    }
}
