package com.tomatolive.rider;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "riders")
public class Rider {

    @Id
    @Column(length = 64, nullable = false, updatable = false)
    private String id;

    @Column(name = "user_id", nullable = false, unique = true, length = 64)
    private String userId;

    @Column(name = "max_capacity", nullable = false)
    private int maxCapacity;

    @Column(name = "active_assignments", nullable = false)
    private int activeAssignments;

    @Column(name = "is_online", nullable = false)
    private boolean isOnline;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column(name = "last_ping_at")
    private Instant lastPingAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected Rider() {
    }

    public Rider(String id, String userId, int maxCapacity) {
        this.id = id != null ? id : UUID.randomUUID().toString();
        this.userId = userId;
        this.maxCapacity = maxCapacity;
        this.activeAssignments = 0;
        this.isOnline = false;
    }

    @PrePersist
    void onCreate() {
        if (this.id == null) {
            this.id = UUID.randomUUID().toString();
        }
        if (this.createdAt == null) {
            this.createdAt = Instant.now();
        }
    }

    public String getId() { return id; }
    public String getUserId() { return userId; }
    public int getMaxCapacity() { return maxCapacity; }
    public int getActiveAssignments() { return activeAssignments; }
    public void setActiveAssignments(int activeAssignments) { this.activeAssignments = activeAssignments; }
    public boolean isOnline() { return isOnline; }
    public void setOnline(boolean online) { isOnline = online; }
    public Double getLastLat() { return lastLat; }
    public void setLastLat(Double lastLat) { this.lastLat = lastLat; }
    public Double getLastLng() { return lastLng; }
    public void setLastLng(Double lastLng) { this.lastLng = lastLng; }
    public Instant getLastPingAt() { return lastPingAt; }
    public void setLastPingAt(Instant lastPingAt) { this.lastPingAt = lastPingAt; }
    public Instant getCreatedAt() { return createdAt; }
}
