package com.readingreport.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 六因子打分权重与候选过滤阈值，全部外置，方便后续用点击/收藏反馈调参。
 */
@ConfigurationProperties(prefix = "recommend")
public class RecommendationProperties {

    private double cosWeight = 0.50;
    private double authorWeight = 0.15;
    private double themeWeight = 0.12;
    private double lengthWeight = 0.10;
    private double toneWeight = 0.08;
    private double readabilityWeight = 0.05;
    /** 同国籍但性别未采集时的折扣分，补齐性别字段后可调回 0.4 */
    private double sameNationalityWeight = 0.2;
    private int topN = 4;
    private int themeTopK = 10;
    private int motifTopK = 10;
    private int toneTopK = 5;
    private int longStayDays = 350;
    private int shortStayDays = 70;
    private boolean excludeLongStay = true;
    /** 过滤文件名带 z-library / 超长数字串的盗版资源，避免污染推荐 */
    private boolean filterSuspiciousTitles = true;
    /** 联网检索：一次最多生成几组检索词 */
    private int keywordLimit = 5;
    /** 联网检索：进入特征抽取与打分的候选上限，控制第三方调用量 */
    private int externalCandidateLimit = 10;
    /** 联网检索：最终返回几本 */
    private int externalTopN = 2;
    /** 联网检索：只保留类目包含该词的书；留空表示不过滤。画像来自小说阅读时用「小说」挡掉社科/纪实 */
    private String externalCategoryKeyword = "小说";

    public double getCosWeight() {
        return cosWeight;
    }

    public void setCosWeight(double cosWeight) {
        this.cosWeight = cosWeight;
    }

    public double getAuthorWeight() {
        return authorWeight;
    }

    public void setAuthorWeight(double authorWeight) {
        this.authorWeight = authorWeight;
    }

    public double getThemeWeight() {
        return themeWeight;
    }

    public void setThemeWeight(double themeWeight) {
        this.themeWeight = themeWeight;
    }

    public double getLengthWeight() {
        return lengthWeight;
    }

    public void setLengthWeight(double lengthWeight) {
        this.lengthWeight = lengthWeight;
    }

    public double getToneWeight() {
        return toneWeight;
    }

    public void setToneWeight(double toneWeight) {
        this.toneWeight = toneWeight;
    }

    public double getReadabilityWeight() {
        return readabilityWeight;
    }

    public void setReadabilityWeight(double readabilityWeight) {
        this.readabilityWeight = readabilityWeight;
    }

    public double getSameNationalityWeight() {
        return sameNationalityWeight;
    }

    public void setSameNationalityWeight(double sameNationalityWeight) {
        this.sameNationalityWeight = sameNationalityWeight;
    }

    public int getTopN() {
        return topN;
    }

    public void setTopN(int topN) {
        this.topN = topN;
    }

    public int getThemeTopK() {
        return themeTopK;
    }

    public void setThemeTopK(int themeTopK) {
        this.themeTopK = themeTopK;
    }

    public int getMotifTopK() {
        return motifTopK;
    }

    public void setMotifTopK(int motifTopK) {
        this.motifTopK = motifTopK;
    }

    public int getToneTopK() {
        return toneTopK;
    }

    public void setToneTopK(int toneTopK) {
        this.toneTopK = toneTopK;
    }

    public int getLongStayDays() {
        return longStayDays;
    }

    public void setLongStayDays(int longStayDays) {
        this.longStayDays = longStayDays;
    }

    public int getShortStayDays() {
        return shortStayDays;
    }

    public void setShortStayDays(int shortStayDays) {
        this.shortStayDays = shortStayDays;
    }

    public boolean isExcludeLongStay() {
        return excludeLongStay;
    }

    public void setExcludeLongStay(boolean excludeLongStay) {
        this.excludeLongStay = excludeLongStay;
    }

    public boolean isFilterSuspiciousTitles() {
        return filterSuspiciousTitles;
    }

    public void setFilterSuspiciousTitles(boolean filterSuspiciousTitles) {
        this.filterSuspiciousTitles = filterSuspiciousTitles;
    }

    public int getKeywordLimit() {
        return keywordLimit;
    }

    public void setKeywordLimit(int keywordLimit) {
        this.keywordLimit = keywordLimit;
    }

    public int getExternalCandidateLimit() {
        return externalCandidateLimit;
    }

    public void setExternalCandidateLimit(int externalCandidateLimit) {
        this.externalCandidateLimit = externalCandidateLimit;
    }

    public int getExternalTopN() {
        return externalTopN;
    }

    public void setExternalTopN(int externalTopN) {
        this.externalTopN = externalTopN;
    }

    public String getExternalCategoryKeyword() {
        return externalCategoryKeyword;
    }

    public void setExternalCategoryKeyword(String externalCategoryKeyword) {
        this.externalCategoryKeyword = externalCategoryKeyword;
    }
}
