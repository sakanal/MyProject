package com.sakanal.web.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sakanal.web.entity.Artist;
import org.apache.ibatis.annotations.Mapper;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author sakanal
 * @since 2023-01-13
 */
@Mapper
public interface ArtistMapper extends BaseMapper<Artist> {

}
