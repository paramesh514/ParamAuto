package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Test

class CarImagePolicyTest {
    @Test fun carTypeClassifiesImageKind() {
        assertEquals(
            CarImagePolicy.Kind.SUV,
            CarImagePolicy.kind("TOYOTA_RAV4_TSS2_2022"))
        assertEquals(
            CarImagePolicy.Kind.SEDAN,
            CarImagePolicy.kind("Toyota Camry"))
        assertEquals(
            CarImagePolicy.Kind.TRUCK,
            CarImagePolicy.kind("Ford F-150"))
        assertEquals(
            CarImagePolicy.Kind.VAN,
            CarImagePolicy.kind("Honda Odyssey"))
        assertEquals(
            CarImagePolicy.Kind.HATCH,
            CarImagePolicy.kind("Toyota Prius"))
    }

    @Test fun noCarTypeGenericImageNoUnknown() {
        assertEquals(
            CarImagePolicy.Kind.GENERIC, CarImagePolicy.kind(null))
        assertEquals(
            CarImagePolicy.Kind.GENERIC, CarImagePolicy.kind(""))
        assertEquals(
            CarImagePolicy.Kind.GENERIC,
            CarImagePolicy.kind("SOMETHING_ELSE"))
        assertEquals("My Car", CarImagePolicy.title(null))
        assertEquals(
            "Toyota Rav4 Tss2 2022",
            CarImagePolicy.title("TOYOTA_RAV4_TSS2_2022"))
    }

    @Test fun sentinelAndUnderscoreModels() {
        assertEquals(
            CarImagePolicy.Kind.SUV,
            CarImagePolicy.kind("HONDA_CR_V_2022"))
        assertEquals(
            CarImagePolicy.Kind.TRUCK,
            CarImagePolicy.kind("FORD_F_150"))
        assertEquals("My Car", CarImagePolicy.title("unknown"))
        assertEquals("My Car", CarImagePolicy.title("null"))
        assertEquals("My Car", CarImagePolicy.title("?"))
        assertEquals(
            CarImagePolicy.Kind.GENERIC,
            CarImagePolicy.kind("CAR_UNKNOWN"))
    }

    @Test fun multiWordFingerprints() {
        assertEquals(
            CarImagePolicy.Kind.SUV,
            CarImagePolicy.kind("TESLA_MODEL_Y"))
        assertEquals(
            CarImagePolicy.Kind.SEDAN,
            CarImagePolicy.kind("TESLA_MODEL_3"))
        assertEquals(
            CarImagePolicy.Kind.SUV,
            CarImagePolicy.kind("HYUNDAI_IONIQ_5"))
        assertEquals(
            CarImagePolicy.Kind.SUV,
            CarImagePolicy.kind("HYUNDAI_SANTA_FE"))
        assertEquals(
            CarImagePolicy.Kind.TRUCK,
            CarImagePolicy.kind("RAM_1500"))
        assertEquals(
            CarImagePolicy.Kind.TRUCK,
            CarImagePolicy.kind("Ford F 150"))
    }

    @Test fun userColors() {
        assertEquals(
            "White",
            CarImagePolicy.colorName(CarImagePolicy.DEFAULT_COLOR))
        assertEquals(
            "Red", CarImagePolicy.colorName(0xFF991B1B.toInt()))
    }
}
