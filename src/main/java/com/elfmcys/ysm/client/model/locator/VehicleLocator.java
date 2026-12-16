package com.elfmcys.ysm.client.model.locator;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.api.model.ModelKind;
import com.elfmcys.ysm.api.model.event.RegisterModelLocatorEvent;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocator;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocatorType;
import java.util.function.Consumer;
import net.minecraft.resources.ResourceLocation;

public class VehicleLocator extends GeoLocatorType {
    private static VehicleLocator INSTANCE;

    public final GeoLocator passenger = register("PassengerLocator");

    @SuppressWarnings("removal")
    private VehicleLocator() {
        super(new ResourceLocation(YesSteveModel.MOD_ID, "vehicle"));
    }

    /** Initializes and freezes declarations on the bootstrap owner before resource workers can read them. */
    public static void init(Consumer<RegisterModelLocatorEvent> post) {
        if (INSTANCE == null) {
            INSTANCE = new VehicleLocator();
            post.accept(new RegisterModelLocatorEvent(ModelKind.VEHICLE, INSTANCE::register));
            INSTANCE.freeze();
        }
    }

    /** The unsuffixed locator owns seat zero. Numbering is independent of baked order and visibility. */
    public int passengerSeat(String boneName) {
        int start = passenger.name().length();
        if (boneName.length() == start)
            return 0;
        if (boneName.charAt(start) == '0')
            return -1;
        // The generic locator lookup strips Unicode digits. Only canonical ASCII names claim numbered seats.
        long number = 0;
        for (int i = start; i < boneName.length(); i++) {
            int digit = boneName.charAt(i) - '0';
            if (digit < 0 || digit > 9)
                return -1;
            number = number * 10 + digit;
            if (number > Integer.MAX_VALUE)
                return -1;
        }
        return number >= 2 ? (int)number - 1 : -1;
    }

    public static VehicleLocator get() {
        if (INSTANCE != null) {
            return INSTANCE;
        }
        throw new IllegalStateException("VehicleLocator has not been initialized");
    }
}
