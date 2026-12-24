package com.tomato.live.tracking;

import com.tomato.live.order.OrderStatus;
import org.springframework.stereotype.Component;

@Component
public class EtaCalculator {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double AVG_CITY_SPEED_KMH = 24.0; // ~0.4 km/min in city traffic

    public double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    /**
     * Computes remaining distance and sensible ETA in minutes based on current order stage.
     */
    public EtaResult calculate(
            OrderStatus status,
            Double riderLat, Double riderLng,
            double restaurantLat, double restaurantLng,
            double deliveryLat, double deliveryLng) {

        if (status == OrderStatus.DELIVERED || status == OrderStatus.CANCELLED) {
            return new EtaResult(0.0, 0);
        }

        double restaurantToCustomerKm = haversineKm(restaurantLat, restaurantLng, deliveryLat, deliveryLng);

        // Rider has picked up food: only rider -> customer leg remains
        if (status == OrderStatus.PICKED_UP && riderLat != null && riderLng != null) {
            double remainingKm = haversineKm(riderLat, riderLng, deliveryLat, deliveryLng);
            int etaMin = Math.max(1, (int) Math.ceil((remainingKm / AVG_CITY_SPEED_KMH) * 60.0));
            return new EtaResult(round2(remainingKm), etaMin);
        }

        // Rider assigned & heading to restaurant: rider -> restaurant -> customer + 2 min pickup buffer
        if (status == OrderStatus.READY && riderLat != null && riderLng != null) {
            double toRestaurantKm = haversineKm(riderLat, riderLng, restaurantLat, restaurantLng);
            double totalKm = toRestaurantKm + restaurantToCustomerKm;
            int etaMin = Math.max(2, (int) Math.ceil((totalKm / AVG_CITY_SPEED_KMH) * 60.0) + 2);
            return new EtaResult(round2(totalKm), etaMin);
        }

        // Order not yet assigned to a rider: delivery distance + prep/dispatch buffer
        int prepBufferMin = switch (status) {
            case PLACED -> 15;
            case ACCEPTED -> 10;
            case READY -> 5;
            default -> 0;
        };
        int travelMin = (int) Math.ceil((restaurantToCustomerKm / AVG_CITY_SPEED_KMH) * 60.0);
        return new EtaResult(round2(restaurantToCustomerKm), Math.max(1, travelMin + prepBufferMin));
    }

    private double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    public record EtaResult(double distanceKm, int etaMinutes) {}
}
