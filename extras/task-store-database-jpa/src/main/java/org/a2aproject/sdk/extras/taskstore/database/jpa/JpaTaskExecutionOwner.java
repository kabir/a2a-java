package org.a2aproject.sdk.extras.taskstore.database.jpa;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import org.jspecify.annotations.Nullable;

/** Durable per-task execution exclusion and epoch anchor. Subject authorization is stored separately. */
@Entity
@Table(name = "a2a_task_execution_owners", indexes = {
        @Index(name = "a2a_task_execution_owner_expiry", columnList = "expires_at, task_id")
})
public class JpaTaskExecutionOwner {

    @Id
    @Column(name = "task_id", nullable = false, length = 255)
    private String taskId;

    @Column(name = "owner_epoch", nullable = false)
    private long ownerEpoch;

    @Column(name = "owner_id", length = 255)
    private @Nullable String ownerId;

    @Column(name = "mode", length = 16)
    private @Nullable String mode;

    @Column(name = "expires_at")
    private @Nullable Instant expiresAt;

    @Column(name = "started", nullable = false)
    private boolean started;

    protected JpaTaskExecutionOwner() {
    }

    public JpaTaskExecutionOwner(String taskId) {
        this.taskId = taskId;
        this.ownerEpoch = 0;
        this.started = false;
    }

    public String getTaskId() {
        return taskId;
    }

    public long getOwnerEpoch() {
        return ownerEpoch;
    }

    public void setOwnerEpoch(long ownerEpoch) {
        this.ownerEpoch = ownerEpoch;
    }

    public @Nullable String getOwnerId() {
        return ownerId;
    }

    public void setOwnerId(@Nullable String ownerId) {
        this.ownerId = ownerId;
    }

    public @Nullable String getMode() {
        return mode;
    }

    public void setMode(@Nullable String mode) {
        this.mode = mode;
    }

    public @Nullable Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(@Nullable Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public boolean isStarted() {
        return started;
    }

    public void setStarted(boolean started) {
        this.started = started;
    }
}
