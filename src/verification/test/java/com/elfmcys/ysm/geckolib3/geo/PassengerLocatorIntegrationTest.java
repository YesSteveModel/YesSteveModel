package com.elfmcys.ysm.geckolib3.geo;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.client.model.locator.VehicleLocator;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocatorType;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.IOException;
import java.nio.ByteBuffer;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.eventbus.api.BusBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class PassengerLocatorIntegrationTest {
    @Test
    void seatNumbersSurviveBakedOrderHolesAndHiddenBones() throws Exception {
        try (var geometry = vehicle(); var state = new GeoModelState()) {
            assertNull(state.passengerPose(0));
            var model = new AnimatedGeoModel(geometry);
            var root = model.getSortedBones().get(0);
            root.setScale(1, 2, 1);
            root.setPosition(0, 8, 0);
            var first = model.getSortedBones().get(geometry.passengerBone(0));
            first.setScale(1, 0.5f, 1);
            assertTrue(state.extract(model));
            var original = state.passengerPose(0);
            assertNotNull(original);
            assertEquals(2.5f, original.m31());
            assertEquals(1, original.m11());
            assertNull(state.passengerPose(1));
            assertEquals(6.5f, state.passengerPose(2).m31());
            assertNull(state.passengerPose(3));

            first.setHidden(true);
            root.setPosition(0, 16, 0);
            assertTrue(state.extract(model));
            assertNull(state.passengerPose(0));
            assertEquals(7, state.passengerPose(2).m31());

            root.setScale(0, 1, 1);
            assertTrue(state.extract(model));
            assertNull(state.passengerPose(2));

            first.setHidden(false);
            root.setScale(1, 1, 1);
            assertTrue(state.extract(model));
            assertEquals(2, state.passengerPose(0).m31());
            assertEquals(2.5f, original.m31());
            assertEquals(1, original.m11());
        }
    }

    @Test
    void onlyCanonicalSeatNumbersCanBindPassengers() {
        VehicleLocator.init(BusBuilder.builder().build()::post);
        var locators = VehicleLocator.get();
        assertEquals(1, locators.passengerSeat("PassengerLocator2"));
        assertEquals(-1, locators.passengerSeat("PassengerLocator02"));
        assertEquals(-1, locators.passengerSeat("PassengerLocator\uFF12"));
        assertEquals(-1, locators.passengerSeat("PassengerLocator2147483648"));
    }

    @Test
    void theLastRegisteredGroupKeepsItsUnsignedIndexThroughExtraction() throws IOException {
        class ExtendedLocators extends GeoLocatorType {
            ExtendedLocators() {
                super(ResourceLocation.tryParse("test:unsigned_locator"));
                for (int i = 0; i < 254; i++)
                    register("Extra" + i + "Locator");
                register("PassengerLocator");
                freeze();
            }
        }
        var locators = new ExtendedLocators();
        var group = locators.getByBoneName("PassengerLocator");
        try (var geometry = bake(locators); var state = new GeoModelState()) {
            var model = new AnimatedGeoModel(geometry);
            assertEquals(2, model.locatorGroup(group).size());
            assertTrue(state.extract(model));
            assertEquals(2, state.locatorGroupSize(group));
        }
    }

    private static GeoModel vehicle() throws IOException {
        VehicleLocator.init(BusBuilder.builder().build()::post);
        return bake(VehicleLocator.get());
    }

    private static GeoModel bake(GeoLocatorType locators) throws IOException {
        var root = BoneProto.newBuilder().setName("root").addPivot(0, 0, 0).addRotate(0, 0, 0).build();
        var model =
            GeoModelProto.newBuilder().addBones(root, seat("PassengerLocator3", 48), seat("PassengerLocator", 16))
                .setCubes(ByteBuffer.allocate(0))
                .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(1).setTextureHeight(1).build()).build();
        try (var input = ArrayBuffer.move(model.toByteArray()); var texture = NativeBuffer.allocate(4)) {
            var baked = NativeBakedModel.bake(input, model.bones().size(), texture, 1, 1, false);
            return new GeoModel("vehicle", model, locators, baked);
        }
    }

    private static BoneProto seat(String name, int y) {
        return BoneProto.newBuilder().setName(name).setParent("root").addPivot(0, y, 0).addRotate(0, 0, 0).build();
    }
}
