package org.evochora.runtime.worldgen;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.evochora.runtime.Config;
import org.evochora.runtime.isa.Instruction;
import org.evochora.runtime.model.Environment;
import org.evochora.runtime.model.Molecule;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Tests which empty stretches {@link InsertionSite} chooses among, and where an insertion begins.
 */
@Tag("unit")
class InsertionSiteTest {

    private static final int ORGANISM_ID = 1;
    private static final int ROW = 4;
    private static final int LABEL_VALUE = 1234;
    private static final int[] FORWARD = {1, 0};
    private static final int[] BACKWARD = {-1, 0};
    private static final int[] ELSEWHERE = {0, 20};

    private Environment env;
    private final GenomeScanLines scanLines = new GenomeScanLines();
    private final GenomeFrame frame = new GenomeFrame();
    private final GenomeFlow flow = new GenomeFlow();

    @BeforeAll
    static void initInstructions() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        env = EnvironmentTestUtils.createEnvironment(new int[]{32, 32}, false);
    }

    private void place(int x, int type, int value) {
        env.setMolecule(new Molecule(type, value), ORGANISM_ID, new int[]{x, ROW});
    }

    /** Places cells that leave an empty stretch of three cells from 1 and one of five cells from 5. */
    private void placeCellsAroundTwoStretches() {
        place(0, Config.TYPE_DATA, 1);
        place(4, Config.TYPE_DATA, 1);
        place(10, Config.TYPE_DATA, 1);
    }

    /** The coordinates an insertion of the given length begins at, over many choices. */
    private Set<Integer> chosenStarts(int length) {
        Set<Integer> starts = new TreeSet<>();
        int[] cell = new int[2];
        for (int seed = 0; seed < 40; seed++) {
            InsertionSite site = new InsertionSite(new Random(seed));
            assertThat(site.choose(env, scanLines, length)).isTrue();
            site.firstCell(env, scanLines, length, cell);
            assertThat(cell[1]).isEqualTo(ROW);
            starts.add(cell[0]);
        }
        return starts;
    }

    @Test
    void choosesAmongEveryStretchThatIsLongEnough() {
        placeCellsAroundTwoStretches();
        scanLines.build(env, ORGANISM_ID, FORWARD, ELSEWHERE);

        assertThat(chosenStarts(3)).containsExactly(1, 5);
        assertThat(chosenStarts(4)).containsExactly(5);
        assertThat(new InsertionSite(new Random(1)).choose(env, scanLines, 6)).isFalse();
    }

    /** An insertion that reads downwards fills the first cells of the stretch, so it begins at the last of them. */
    @Test
    void anInsertionAlongABackwardDirectionVectorBeginsAtTheLastCellItFills() {
        placeCellsAroundTwoStretches();
        scanLines.build(env, ORGANISM_ID, BACKWARD, ELSEWHERE);

        assertThat(chosenStarts(2)).containsExactly(2, 6);
    }

    @Test
    void awayFromExecutionOnlyAStretchBehindAJumpIsChosen() {
        // A label, then an empty stretch execution passes, a jump, then an empty stretch it never reaches
        place(0, Config.TYPE_LABEL, LABEL_VALUE);
        place(5, Config.TYPE_CODE, Instruction.getInstructionIdByName("JMPI"));
        place(6, Config.TYPE_LABELREF, LABEL_VALUE);
        place(12, Config.TYPE_DATA, 1);
        scanLines.build(env, ORGANISM_ID, FORWARD, ELSEWHERE);
        frame.build(env, scanLines);

        assertThat(chosenStarts(3)).containsExactly(1, 7);
        int[] cell = new int[2];
        for (int seed = 0; seed < 20; seed++) {
            InsertionSite site = new InsertionSite(new Random(seed));
            assertThat(site.chooseAwayFromExecution(env, frame, flow, 3)).isTrue();
            site.firstCell(env, scanLines, 3, cell);
            assertThat(cell).containsExactly(7, ROW);
        }
        assertThat(new InsertionSite(new Random(1)).chooseAwayFromExecution(env, frame, flow, 6)).isFalse();
    }
}
