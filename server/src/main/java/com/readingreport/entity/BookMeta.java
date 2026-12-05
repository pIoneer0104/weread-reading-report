package com.readingreport.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@TableName("book_meta")
public class BookMeta {

    @TableId(type = IdType.AUTO)
    private Long id;
    private String bookId;
    private String intro;
    private Integer wordCount;
    private Integer chapterCount;
    private Integer avgChapterWords;
    private Boolean isAnthology;
    private BigDecimal rating;
    private LocalDateTime fetchedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getBookId() {
        return bookId;
    }

    public void setBookId(String bookId) {
        this.bookId = bookId;
    }

    public String getIntro() {
        return intro;
    }

    public void setIntro(String intro) {
        this.intro = intro;
    }

    public Integer getWordCount() {
        return wordCount;
    }

    public void setWordCount(Integer wordCount) {
        this.wordCount = wordCount;
    }

    public Integer getChapterCount() {
        return chapterCount;
    }

    public void setChapterCount(Integer chapterCount) {
        this.chapterCount = chapterCount;
    }

    public Integer getAvgChapterWords() {
        return avgChapterWords;
    }

    public void setAvgChapterWords(Integer avgChapterWords) {
        this.avgChapterWords = avgChapterWords;
    }

    public Boolean getIsAnthology() {
        return isAnthology;
    }

    public void setIsAnthology(Boolean isAnthology) {
        this.isAnthology = isAnthology;
    }

    public BigDecimal getRating() {
        return rating;
    }

    public void setRating(BigDecimal rating) {
        this.rating = rating;
    }

    public LocalDateTime getFetchedAt() {
        return fetchedAt;
    }

    public void setFetchedAt(LocalDateTime fetchedAt) {
        this.fetchedAt = fetchedAt;
    }
}
