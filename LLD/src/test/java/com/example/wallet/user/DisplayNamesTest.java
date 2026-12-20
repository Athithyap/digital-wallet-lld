package com.example.wallet.user;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class DisplayNamesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Ravi Kumar          | Ravi K.",
            "Asha Rao            | Asha R.",
            "Meera               | Meera",
            "  Kabir   Raj  Shah | Kabir S.",
    })
    void showsFirstNameAndLastInitial(String full, String expected) {
        assertThat(DisplayNames.shortName(full)).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource({"''", "'   '"})
    void blankBecomesNull(String full) {
        assertThat(DisplayNames.shortName(full)).isNull();
    }
}
