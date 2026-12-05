package com.readingreport;

import com.readingreport.entity.BookMeta;
import com.readingreport.mapper.BookFeatureMapper;
import com.readingreport.mapper.BookMapper;
import com.readingreport.mapper.BookMetaMapper;
import com.readingreport.mapper.PreferTimeMapper;
import com.readingreport.mapper.ReadStatMapper;
import com.readingreport.mapper.ReportMapper;
import com.readingreport.mapper.ShelfItemMapper;
import com.readingreport.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@Transactional
class MapperSmokeTest {

    @Autowired
    private UserMapper userMapper;
    @Autowired
    private BookMapper bookMapper;
    @Autowired
    private BookMetaMapper bookMetaMapper;
    @Autowired
    private BookFeatureMapper bookFeatureMapper;
    @Autowired
    private ShelfItemMapper shelfItemMapper;
    @Autowired
    private ReadStatMapper readStatMapper;
    @Autowired
    private PreferTimeMapper preferTimeMapper;
    @Autowired
    private ReportMapper reportMapper;

    @Test
    void allTablesAreReachable() {
        assertTrue(userMapper.selectCount(null) >= 0);
        assertTrue(bookMapper.selectCount(null) >= 0);
        assertTrue(bookMetaMapper.selectCount(null) >= 0);
        assertTrue(bookFeatureMapper.selectCount(null) >= 0);
        assertTrue(shelfItemMapper.selectCount(null) >= 0);
        assertTrue(readStatMapper.selectCount(null) >= 0);
        assertTrue(preferTimeMapper.selectCount(null) >= 0);
        assertTrue(reportMapper.selectCount(null) >= 0);
    }

    @Test
    void bookMetaRoundTripKeepsBooleanAndDecimal() {
        BookMeta meta = new BookMeta();
        meta.setBookId("smoke_test_book");
        meta.setIntro("冒烟测试");
        meta.setChapterCount(12);
        meta.setAvgChapterWords(6500);
        meta.setIsAnthology(true);
        meta.setRating(new BigDecimal("88.5"));

        bookMetaMapper.insert(meta);
        assertNotNull(meta.getId());

        BookMeta loaded = bookMetaMapper.selectById(meta.getId());
        assertEquals("smoke_test_book", loaded.getBookId());
        assertTrue(loaded.getIsAnthology());
        assertEquals(0, new BigDecimal("88.5").compareTo(loaded.getRating()));
    }
}
