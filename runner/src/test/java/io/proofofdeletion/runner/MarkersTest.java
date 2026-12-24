package io.proofofdeletion.runner;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MarkersTest {

    @Test
    void theSameSeedPlantsTheSameMarkersAndAnotherSeedDoesNot() {
        assertThat(new Markers(7).plant(3, "email")).isEqualTo(new Markers(7).plant(3, "email"));
        assertThat(new Markers(8).plant(3, "email")).isNotEqualTo(new Markers(7).plant(3, "email"));
    }

    @Test
    void everyUserAndFieldHasItsOwn() {
        var markers = new Markers(1);

        assertThat(markers.plant(0, "name")).isNotEqualTo(markers.plant(0, "email"))
                .isNotEqualTo(markers.plant(1, "name"));
    }

    @Test
    void findsTheOwnersInAnyText() {
        var markers = new Markers(1);
        String first = markers.plant(0, "name");
        String second = markers.plant(5, "body");

        assertThat(markers.usersIn("{\"text\":\"printer " + second + "\",\"by\":\"" + first + "@example.test\"}"))
                .containsExactly(0, 5);
        assertThat(markers.usersIn(new Markers(2).plant(0, "name") + " nothing else")).isEmpty();
    }
}
