package com.readingreport.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.readingreport.entity.ShelfItem;
import com.readingreport.entity.User;
import com.readingreport.mapper.ShelfItemMapper;
import com.readingreport.mapper.UserMapper;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 开发期固定用户。Day 15 接入登录后由真实用户替换。
 */
@Service
public class DevUserService {

    private static final String DEV_VID = "dev";

    private final UserMapper userMapper;
    private final ShelfItemMapper shelfItemMapper;

    public DevUserService(UserMapper userMapper, ShelfItemMapper shelfItemMapper) {
        this.userMapper = userMapper;
        this.shelfItemMapper = shelfItemMapper;
    }

    public User get() {
        // 调试接口优先跟随真正有书架数据的用户，避免隔离测试建出的空 dev 用户把数据挡住
        List<User> users = userMapper.selectList(new LambdaQueryWrapper<User>()
                .orderByAsc(User::getId));
        User best = null;
        long bestCount = 0;
        for (User candidate : users) {
            long count = shelfItemMapper.selectCount(new LambdaQueryWrapper<ShelfItem>()
                    .eq(ShelfItem::getUserId, candidate.getId()));
            if (count > bestCount) {
                best = candidate;
                bestCount = count;
            }
        }
        if (best != null) {
            return best;
        }
        User user = userMapper.selectOne(new LambdaQueryWrapper<User>().eq(User::getVid, DEV_VID));
        if (user == null) {
            user = new User();
            user.setVid(DEV_VID);
            user.setNickname("开发测试用户");
            user.setApiKeyCipher("DEV_PLACEHOLDER");
            userMapper.insert(user);
        }
        return user;
    }
}
