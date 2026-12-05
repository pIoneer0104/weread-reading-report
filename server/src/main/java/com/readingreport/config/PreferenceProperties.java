package com.readingreport.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 偏好聚合的权重与阈值全部外置，接真实反馈后只调这里，不改代码。
 */
@ConfigurationProperties(prefix = "preference")
public class PreferenceProperties {

    private double weightFinished = 1.0;
    private double weightProgress = 0.7;
    private double weightMarked = 0.5;
    private double weightLight = 0.2;
    private int progressThreshold = 60;
    private double motifMinWeight = 0.5;
    private double motifCoverageThreshold = 0.6;
    private int motifFallbackTopN = 3;
    private int yearMinBooks = 3;

    public double getWeightFinished() {
        return weightFinished;
    }

    public void setWeightFinished(double weightFinished) {
        this.weightFinished = weightFinished;
    }

    public double getWeightProgress() {
        return weightProgress;
    }

    public void setWeightProgress(double weightProgress) {
        this.weightProgress = weightProgress;
    }

    public double getWeightMarked() {
        return weightMarked;
    }

    public void setWeightMarked(double weightMarked) {
        this.weightMarked = weightMarked;
    }

    public double getWeightLight() {
        return weightLight;
    }

    public void setWeightLight(double weightLight) {
        this.weightLight = weightLight;
    }

    public int getProgressThreshold() {
        return progressThreshold;
    }

    public void setProgressThreshold(int progressThreshold) {
        this.progressThreshold = progressThreshold;
    }

    public double getMotifMinWeight() {
        return motifMinWeight;
    }

    public void setMotifMinWeight(double motifMinWeight) {
        this.motifMinWeight = motifMinWeight;
    }

    public double getMotifCoverageThreshold() {
        return motifCoverageThreshold;
    }

    public void setMotifCoverageThreshold(double motifCoverageThreshold) {
        this.motifCoverageThreshold = motifCoverageThreshold;
    }

    public int getMotifFallbackTopN() {
        return motifFallbackTopN;
    }

    public void setMotifFallbackTopN(int motifFallbackTopN) {
        this.motifFallbackTopN = motifFallbackTopN;
    }

    public int getYearMinBooks() {
        return yearMinBooks;
    }

    public void setYearMinBooks(int yearMinBooks) {
        this.yearMinBooks = yearMinBooks;
    }
}
