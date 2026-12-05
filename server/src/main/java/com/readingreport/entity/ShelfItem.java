package com.readingreport.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDateTime;

@TableName("shelf_item")
public class ShelfItem {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String bookId;
    private Integer readingProgress;
    private Integer markedStatus;
    private Boolean everRead;
    private Boolean everFinished;
    private LocalDateTime lastReadAt;
    private LocalDateTime shelfRefAt;
    private LocalDateTime finishAt;
    private Integer readTimeSeconds;
    private Integer noteCount;
    private Integer bookmarkCount;
    private Boolean isTop;
    private Boolean isSecret;
    private LocalDateTime syncedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getBookId() {
        return bookId;
    }

    public void setBookId(String bookId) {
        this.bookId = bookId;
    }

    public Integer getReadingProgress() {
        return readingProgress;
    }

    public void setReadingProgress(Integer readingProgress) {
        this.readingProgress = readingProgress;
    }

    public Integer getMarkedStatus() {
        return markedStatus;
    }

    public void setMarkedStatus(Integer markedStatus) {
        this.markedStatus = markedStatus;
    }

    public Boolean getEverRead() {
        return everRead;
    }

    public void setEverRead(Boolean everRead) {
        this.everRead = everRead;
    }

    public Boolean getEverFinished() {
        return everFinished;
    }

    public void setEverFinished(Boolean everFinished) {
        this.everFinished = everFinished;
    }

    public LocalDateTime getLastReadAt() {
        return lastReadAt;
    }

    public void setLastReadAt(LocalDateTime lastReadAt) {
        this.lastReadAt = lastReadAt;
    }

    public LocalDateTime getShelfRefAt() {
        return shelfRefAt;
    }

    public void setShelfRefAt(LocalDateTime shelfRefAt) {
        this.shelfRefAt = shelfRefAt;
    }

    public LocalDateTime getFinishAt() {
        return finishAt;
    }

    public void setFinishAt(LocalDateTime finishAt) {
        this.finishAt = finishAt;
    }

    public Integer getReadTimeSeconds() {
        return readTimeSeconds;
    }

    public void setReadTimeSeconds(Integer readTimeSeconds) {
        this.readTimeSeconds = readTimeSeconds;
    }

    public Integer getNoteCount() {
        return noteCount;
    }

    public void setNoteCount(Integer noteCount) {
        this.noteCount = noteCount;
    }

    public Integer getBookmarkCount() {
        return bookmarkCount;
    }

    public void setBookmarkCount(Integer bookmarkCount) {
        this.bookmarkCount = bookmarkCount;
    }

    public Boolean getIsTop() {
        return isTop;
    }

    public void setIsTop(Boolean isTop) {
        this.isTop = isTop;
    }

    public Boolean getIsSecret() {
        return isSecret;
    }

    public void setIsSecret(Boolean isSecret) {
        this.isSecret = isSecret;
    }

    public LocalDateTime getSyncedAt() {
        return syncedAt;
    }

    public void setSyncedAt(LocalDateTime syncedAt) {
        this.syncedAt = syncedAt;
    }
}
