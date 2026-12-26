package org.evochora.runtime.instructions;

import org.evochora.runtime.Config;
import org.evochora.runtime.Simulation;
import org.evochora.test.utils.SimulationTestUtils;
import org.evochora.runtime.isa.Instruction;

import org.evochora.runtime.model.Molecule;
import org.evochora.runtime.model.Organism;
import org.evochora.runtime.model.ValueBounds;
import org.evochora.runtime.model.Environment;
import org.evochora.test.utils.EnvironmentTestUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Tag;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Contains low-level unit tests for the execution of bitwise instructions by the virtual machine.
 * Each test sets up a specific state, executes a single instruction, and verifies the precise bitwise outcome.
 * These tests operate on an in-memory simulation and do not require external resources.
 */
public class VMBitwiseInstructionTest {

    private Environment environment;
    private Organism org;
    private Simulation sim;
    private final int[] startPos = new int[]{5, 5};

    @BeforeAll
    static void init() {
        Instruction.init();
    }

    @BeforeEach
    void setUp() {
        environment = EnvironmentTestUtils.createEnvironment(new int[]{96, 96}, true);
        sim = SimulationTestUtils.createSimulation(environment);
        org = Organism.create(sim, startPos, 10000);
        sim.addOrganism(org);
    }

    private void placeInstruction(String name) {
        int opcode = Instruction.getInstructionIdByName(name);
        environment.setMolecule(new Molecule(Config.TYPE_CODE, opcode), org.getIp());
    }

    private void placeInstruction(String name, Integer... args) {
        placeInstruction(name);
        int[] currentPos = org.getIp();
        for (int arg : args) {
            currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);            environment.setMolecule(new Molecule(Config.TYPE_DATA, arg), currentPos);
        }
    }

    private void placeInstruction(String name, int reg, int immediateValue) {
        placeInstruction(name);
        int[] currentPos = org.getIp();
        currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);        environment.setMolecule(new Molecule(Config.TYPE_DATA, reg), currentPos);
        currentPos = org.getNextInstructionPosition(currentPos, org.getDv(), environment);        environment.setMolecule(Molecule.fromInt(immediateValue), currentPos);
    }

    /**
     * Tests the ANDS (Bitwise AND Stack) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testAnds() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("ANDS");
        sim.tick();
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1000).toInt());
    }

    /**
     * Tests the ANDI (Bitwise AND Immediate) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testAndi() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("ANDI", 0, 0b1100);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1000).toInt());
    }

    /**
     * Tests the ANDR (Bitwise AND Register) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testAndr() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("ANDR", 0, 1);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1000).toInt());
    }

    /**
     * Tests the ORS (Bitwise OR Stack) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testOrs() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("ORS");
        sim.tick();
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1110).toInt());
    }

    /**
     * Tests the ORI (Bitwise OR Immediate) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testOri() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("ORI", 0, 0b0101);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1111).toInt());
    }

    /**
     * Tests the ORR (Bitwise OR Register) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testOrr() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b0101).toInt());
        placeInstruction("ORR", 0, 1);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1111).toInt());
    }

    /**
     * Tests the XORS (Bitwise XOR Stack) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testXors() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("XORS");
        sim.tick();
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, 0b0110).toInt());
    }

    /**
     * Tests the XORI (Bitwise XOR Immediate) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testXori() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("XORI", 0, 0b0110);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
    }

    /**
     * Tests the XORR (Bitwise XOR Register) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testXorr() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b0110).toInt());
        placeInstruction("XORR", 0, 1);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
    }

    /**
     * Tests the NOT (Bitwise NOT Register) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testNot() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("NOT", 0);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1010).toInt());
    }

    /**
     * Tests the NOTS (Bitwise NOT Stack) instruction.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testNots() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("NOTS");
        sim.tick();
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1010).toInt());
    }

    /**
     * Tests the SHLR (Shift Left Register) and SHRR (Shift Right Register) instructions.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testShiftRegisterVariants() {
        // SHLR / SHRR
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 3).toInt());
        placeInstruction("SHLR", 0, 1);
        sim.tick();
        int valL = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(valL).isEqualTo(1 << 3);

        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 8).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("SHRR", 0, 1);
        sim.tick();
        int valR = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(valR).isEqualTo(8 >> 2);
    }

    /**
     * A left shift takes its amount literally: the bits shifted out of the value field are gone,
     * and an amount at or beyond the width, also one beyond the width of a Java {@code int},
     * leaves the empty pattern.
     */
    @Test
    @Tag("unit")
    void shlrPastTheWidthLeavesTheEmptyPattern() {
        assertThat(shiftByRegister("SHLR", 3, Config.VALUE_BITS - 1)).isEqualTo(ValueBounds.MIN_VALUE);
        assertThat(shiftByRegister("SHLR", 3, Config.VALUE_BITS)).isZero();
        assertThat(shiftByRegister("SHLR", 3, Integer.SIZE)).isZero();
    }

    /**
     * A right shift keeps the sign, and an amount at or beyond the width leaves only the fill.
     */
    @Test
    @Tag("unit")
    void shrrPastTheWidthLeavesOnlyTheSignFill() {
        assertThat(shiftByRegister("SHRR", ValueBounds.MAX_VALUE, Config.VALUE_BITS)).isZero();
        assertThat(shiftByRegister("SHRR", -8, Config.VALUE_BITS)).isEqualTo(-1);
        assertThat(shiftByRegister("SHRR", -8, Integer.SIZE + 1)).isEqualTo(-1);
    }

    /**
     * A negative amount shifts in the other direction by its magnitude.
     */
    @Test
    @Tag("unit")
    void aNegativeShiftAmountShiftsTheOtherWay() {
        assertThat(shiftByRegister("SHLR", 12, -2)).isEqualTo(3);
        assertThat(shiftByRegister("SHRR", 3, -2)).isEqualTo(12);
    }

    /**
     * Shifts a DATA value held in the first data register by an amount held in the second one.
     *
     * @param name The register variant of the shift, {@code SHLR} or {@code SHRR}.
     * @param value The value to shift.
     * @param amount The shift amount.
     * @return The value the first data register holds afterwards.
     */
    private int shiftByRegister(String name, int value, int amount) {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, value).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, amount).toInt());
        placeInstruction(name, 0, 1);
        sim.tick();
        return Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
    }

    /**
     * Tests the bitwise rotation instructions (ROTR, ROTI, ROTS).
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testRotateRegisterAndImmediateAndStack() {
        // ROTR: rotate left by positive amount in register; negative rotates right
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b0001_0011).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 2).toInt());
        placeInstruction("ROTR", 0, 1);
        sim.tick();
        int rotr = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue() & ((1 << Config.VALUE_BITS) - 1);
        assertThat(rotr).isEqualTo(((0b0001_0011 << 2) | (0b0001_0011 >>> (Config.VALUE_BITS - 2))) & ((1 << Config.VALUE_BITS) - 1));

        // ROTI: negative amount rotates right
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1000_0001).toInt());
        placeInstruction("ROTI", 0, -1);
        sim.tick();
        int roti = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue() & ((1 << Config.VALUE_BITS) - 1);
        assertThat(roti).isEqualTo(((0b1000_0001 >>> 1) | (0b1000_0001 << (Config.VALUE_BITS - 1))) & ((1 << Config.VALUE_BITS) - 1));

        // ROTS: amount on top, then value; rotates by 0 and by full bit width
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010_0001).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0).toInt());
        placeInstruction("ROTS");
        sim.tick();
        int rot0 = Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue() & ((1 << Config.VALUE_BITS) - 1);
        assertThat(rot0).isEqualTo(0b1010_0001);

        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010_0001).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, Config.VALUE_BITS).toInt());
        placeInstruction("ROTS");
        sim.tick();
        int rotW = Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue() & ((1 << Config.VALUE_BITS) - 1);
        assertThat(rotW).isEqualTo(0b1010_0001);
    }

    /**
     * Tests the population count instructions (PCNR, PCNS), which count set bits.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testPopulationCountRegisterAndStack() {
        // PCNR
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1111_0001).toInt());
        placeInstruction("PCNR", 0, 1);
        sim.tick();
        int cnt = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(cnt).isEqualTo(5);

        // PCNS
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010_1010).toInt());
        placeInstruction("PCNS");
        sim.tick();
        int cntS = Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue();
        assertThat(cntS).isEqualTo(4);
    }

    /**
     * Tests the success cases for the Bit Scan Nth instructions (BSNR, BSNI, BSNS),
     * which find the Nth set bit from the right or left.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testBitScanNthSuccessAndEdges() {
        // BSNR with N=1 (first set bit from right)
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1010_1000).toInt());
        org.writeOperand(2, new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("BSNR", 0, 1, 2);
        sim.tick();
        int mask1 = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(mask1).isEqualTo(0b0000_1000);

        // BSNI with N=-1 (first set bit from left)
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b0010_1000).toInt());
        placeInstruction("BSNI", 0, 1, -1);
        sim.tick();
        int maskL = Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue();
        assertThat(maskL).isEqualTo(0b0010_0000);

        // BSNS with N popped first, then Src; test N=1 and N=-1
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b0000_1010).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 1).toInt());
        placeInstruction("BSNS");
        sim.tick();
        int maskS1 = Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue();
        assertThat(maskS1).isEqualTo(0b0000_0010);

        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b0100_0001).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, -1).toInt());
        placeInstruction("BSNS");
        sim.tick();
        int maskS2 = Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue();
        assertThat(maskS2).isEqualTo(0b0100_0000);
    }

    /**
     * Tests the failure cases for the Bit Scan Nth instructions, such as when N is zero
     * or out of bounds.
     * This is a unit test for the VM's instruction logic.
     */
    @Test
    @Tag("unit")
    void testBitScanNthFailure() {
        // N=0 -> failure, dest set to 0
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 123).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("BSNI", 0, 1, 0);
        sim.tick();
        assertThat(Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue()).isEqualTo(0);

        // N out of bounds -> failure
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 999).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b0011).toInt());
        placeInstruction("BSNR", 0, 1, 2); // but set N register below
        org.writeOperand(2, new Molecule(Config.TYPE_DATA, 3).toInt());
        sim.tick();
        assertThat(Molecule.fromInt((Integer) org.readOperand(0)).toScalarValue()).isEqualTo(0);

        // Stack variant failure: push 0
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b0011).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 4).toInt());
        placeInstruction("BSNS");
        sim.tick();
        assertThat(Molecule.fromInt((Integer) org.getDataStack().pop()).toScalarValue()).isEqualTo(0);
    }

    // --- NOR ---
    /**
     * Tests the NORR (Bitwise NOR Register) instruction.
     * NOR = ~(a | b)
     */
    @Test
    @Tag("unit")
    void testNorr() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("NORR", 0, 1);
        sim.tick();
        // NOR(1010, 1100) = ~(1110) = ...0001
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1110).toInt());
    }

    /**
     * Tests the NORI (Bitwise NOR Immediate) instruction.
     */
    @Test
    @Tag("unit")
    void testNori() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("NORI", 0, 0b0101);
        sim.tick();
        // NOR(1010, 0101) = ~(1111) = ...0000
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1111).toInt());
    }

    /**
     * Tests the NORS (Bitwise NOR Stack) instruction.
     */
    @Test
    @Tag("unit")
    void testNors() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b0100).toInt());
        placeInstruction("NORS");
        sim.tick();
        // NOR(0100, 1010) = ~(1110) = ...0001
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1110).toInt());
    }

    // --- EQU (XNOR) ---
    /**
     * Tests the EQUR (Bitwise XNOR/Equivalence Register) instruction.
     * EQU = ~(a ^ b) - bits are 1 where a and b are equal
     */
    @Test
    @Tag("unit")
    void testEqur() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("EQUR", 0, 1);
        sim.tick();
        // EQU(1010, 1100) = ~(0110) = ...1001
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b0110).toInt());
    }

    /**
     * Tests the EQUI (Bitwise XNOR Immediate) instruction.
     */
    @Test
    @Tag("unit")
    void testEqui() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1111).toInt());
        placeInstruction("EQUI", 0, 0b1111);
        sim.tick();
        // EQU(1111, 1111) = ~(0000) = all 1s
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, ~0).toInt());
    }

    /**
     * Tests the EQUS (Bitwise XNOR Stack) instruction.
     */
    @Test
    @Tag("unit")
    void testEqus() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("EQUS");
        sim.tick();
        // EQU(1010, 1010) = ~(0000) = all 1s
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, ~0).toInt());
    }

    // --- ADN (AND-NOT) ---
    /**
     * Tests the ADNR (AND-NOT Register) instruction.
     * ADN = a & ~b - clears bits in a that are set in b
     */
    @Test
    @Tag("unit")
    void testAdnr() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1111).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b0101).toInt());
        placeInstruction("ADNR", 0, 1);
        sim.tick();
        // ADN(1111, 0101) = 1111 & ~0101 = 1111 & 1010 = 1010
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
    }

    /**
     * Tests the ADNI (AND-NOT Immediate) instruction.
     */
    @Test
    @Tag("unit")
    void testAdni() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1111).toInt());
        placeInstruction("ADNI", 0, 0b0011);
        sim.tick();
        // ADN(1111, 0011) = 1111 & ~0011 = 1111 & 1100 = 1100
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
    }

    /**
     * Tests the ADNS (AND-NOT Stack) instruction.
     */
    @Test
    @Tag("unit")
    void testAdns() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b0011).toInt()); // b (mask to clear)
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1111).toInt()); // a
        placeInstruction("ADNS");
        sim.tick();
        // ADN(1111, 0011) = 1111 & ~0011 = 1100
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1100).toInt());
    }

    // --- ORN (OR-NOT) ---
    /**
     * Tests the ORNR (OR-NOT Register) instruction.
     * ORN = a | ~b
     */
    @Test
    @Tag("unit")
    void testOrnr() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b0000).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1111).toInt());
        placeInstruction("ORNR", 0, 1);
        sim.tick();
        // ORN(0000, 1111) = 0000 | ~1111 = 0000 | ...0000 = ...0000
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1111).toInt());
    }

    /**
     * Tests the ORNI (OR-NOT Immediate) instruction.
     */
    @Test
    @Tag("unit")
    void testOrni() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        placeInstruction("ORNI", 0, 0b1100);
        sim.tick();
        // ORN(1010, 1100) = 1010 | ~1100 = 1010 | ...0011 = ...1011
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1010 | ~0b1100).toInt());
    }

    /**
     * Tests the ORNS (OR-NOT Stack) instruction.
     */
    @Test
    @Tag("unit")
    void testOrns() {
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b1111).toInt()); // b
        org.getDataStack().push(new Molecule(Config.TYPE_DATA, 0b0000).toInt()); // a
        placeInstruction("ORNS");
        sim.tick();
        // ORN(0000, 1111) = 0000 | ~1111 = ...0000
        assertThat(org.getDataStack().pop()).isEqualTo(new Molecule(Config.TYPE_DATA, ~0b1111).toInt());
    }

    // --- DATA/STATE value compatibility ---
    /**
     * Tests that ANDR combines a STATE register with a DATA register and keeps the type of the
     * first operand.
     */
    @Test
    @Tag("unit")
    void testAndrStateRegisterWithDataRegister() {
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_DATA, 0b1100).toInt());
        placeInstruction("ANDR", 0, 1);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_STATE, 0b1000).toInt());
    }

    /**
     * Tests that ORR combines a DATA register with a STATE register and keeps the type of the
     * first operand, so the result is DATA.
     */
    @Test
    @Tag("unit")
    void testOrrDataRegisterWithStateRegister() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_STATE, 0b0101).toInt());
        placeInstruction("ORR", 0, 1);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1111).toInt());
    }

    /**
     * Tests that SHLR accepts a shift amount held in a STATE register.
     */
    @Test
    @Tag("unit")
    void testShlrWithStateShiftAmount() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_STATE, 3).toInt());
        placeInstruction("SHLR", 0, 1);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 1 << 3).toInt());
    }

    /**
     * Tests that SHLI shifts a STATE value, where the immediate shift amount adopts the STATE type
     * of the value operand.
     */
    @Test
    @Tag("unit")
    void testShliOnStateValueRegister() {
        org.writeOperand(0, new Molecule(Config.TYPE_STATE, 1).toInt());
        placeInstruction("SHLI", 0, 3);
        sim.tick();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_STATE, 1 << 3).toInt());
    }

    /**
     * Tests that a bitwise operation still fails on operand types that are not value-compatible.
     */
    @Test
    @Tag("unit")
    void testAndrFailsOnIncompatibleTypes() {
        org.writeOperand(0, new Molecule(Config.TYPE_DATA, 0b1010).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_ENERGY, 0b1100).toInt());
        placeInstruction("ANDR", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_DATA, 0b1010).toInt());
    }

    /**
     * Tests that a shift still fails when the amount is neither DATA nor STATE.
     */
    @Test
    @Tag("unit")
    void testShlrFailsOnNonDataCompatibleShiftAmount() {
        org.writeOperand(0, new Molecule(Config.TYPE_ENERGY, 1).toInt());
        org.writeOperand(1, new Molecule(Config.TYPE_ENERGY, 3).toInt());
        placeInstruction("SHLR", 0, 1);
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Shift amount");
        assertThat(org.readOperand(0)).isEqualTo(new Molecule(Config.TYPE_ENERGY, 1).toInt());
    }

    /**
     * Verifies that NOTS fails with a data stack overflow when its operand leaves the stack at the
     * depth limit, so that the result finds no room and nothing is pushed.
     */
    @Test
    @Tag("unit")
    void testNotsDataStackOverflow() {
        int filler = new Molecule(Config.TYPE_DATA, 1).toInt();
        for (int i = 0; i < Config.DS_MAX_DEPTH + 1; i++) {
            org.getDataStack().push(filler);
        }

        placeInstruction("NOTS");
        sim.tick();

        assertThat(org.isInstructionFailed()).isTrue();
        assertThat(org.getFailureReason()).contains("Data stack overflow");
        assertThat(org.getDataStack()).hasSize(Config.DS_MAX_DEPTH);
    }
}
