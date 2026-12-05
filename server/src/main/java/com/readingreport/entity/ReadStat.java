package com.readingreport.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.LocalDate;
import java.time.LocalDateTime;

@TableName("read_stat")
public class ReadStat {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long userId;
    private String periodType;
    private LocalDate periodStart;
    private Integer totalReadTime;
    private Integer readDays;
    private Integer dayAvgReadTime;
    private Integer listenTime;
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

    public String getPeriodType() {
        return periodType;
    }

    public void setPeriodType(String periodType) {
        this.periodType = periodType;
    }

    public LocalDate getPeriodStart() {
        return periodStart;
    }

    public void setPeriodStart(LocalDate periodStart) {
        this.periodStart = periodStart;
    }

    public Integer getTotalReadTime() {
        return totalReadTime;
    }

    public void setTotalReadTime(Integer totalReadTime) {
        this.totalReadTime = totalReadTime;
    }

    public Integer getReadDays() {
        return readDays;
    }

    public void setReadDays(Integer readDays) {
        this.readDays = readDays;
    }

    public Integer getDayAvgReadTime() {
        return dayAvgReadTime;
    }

    public void setDayAvgReadTime(Integer dayAvgReadTime) {
        this.dayAvgReadTime = dayAvgReadTime;
    }

    public Integer getListenTime() {
        return listenTime;
    }

    public void setListenTime(Integer listenTime) {
        this.listenTime = listenTime;
    }

    public LocalDateTime getSyncedAt() {
        return syncedAt;
    }

    public void setSyncedAt(LocalDateTime syncedAt) {
        this.syncedAt = syncedAt;
    }
}
