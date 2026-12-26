package org.evochora.runtime.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.evochora.runtime.Config;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Tests which texts {@link Molecule#parse(String)} reads as a molecule, and with which reason it rejects
 * the others.
 */
@Tag("unit")
class MoleculeParseTest {

    @Test
    void readsTypeAndValue() {
        assertThat(Molecule.parse("ENERGY:100")).isEqualTo(new Molecule(Config.TYPE_ENERGY, 100));
        assertThat(Molecule.parse(" data : -7 ")).isEqualTo(new Molecule(Config.TYPE_DATA, -7));
        assertThat(Molecule.parse("DATA:524287")).isEqualTo(new Molecule(Config.TYPE_DATA, ValueBounds.MAX_VALUE));
        assertThat(Molecule.parse("DATA:-524288")).isEqualTo(new Molecule(Config.TYPE_DATA, ValueBounds.MIN_VALUE));
    }

    @ParameterizedTest
    @CsvSource({
        "ENERGY, which is not of the form TYPE:VALUE",
        "ENERGY:10:2, which is not of the form TYPE:VALUE",
        "ENERGY:10:, which is not of the form TYPE:VALUE",
        "FOOD:10, whose type is no molecule type",
        ":10, whose type is no molecule type",
        "ENERGY:, whose value is no integer",
        "ENERGY:1.5, whose value is no integer",
        "ENERGY:524288, whose value is not between -524288 and 524287",
        "ENERGY:-524289, whose value is not between -524288 and 524287",
        "ENERGY:99999999999, whose value is not between -524288 and 524287"})
    void aTextThatIsNoMoleculeIsRejectedWithItsReason(String text, String reason) {
        assertThatThrownBy(() -> Molecule.parse(text))
            .isInstanceOfSatisfying(Molecule.ParseException.class, e -> {
                assertThat(e.text()).isEqualTo(text);
                assertThat(e.reason()).isEqualTo(reason);
            })
            .hasMessage("Invalid molecule '" + text + "', " + reason);
    }
}
