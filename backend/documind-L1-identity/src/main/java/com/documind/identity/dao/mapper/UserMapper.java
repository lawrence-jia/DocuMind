package com.documind.identity.dao.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.documind.identity.dao.entity.UserDO;

/**
 * 用户数据访问层（Mapper / DAO）
 *
 * <p>负责与数据库 {@code t_user} 表进行交互。在 MyBatis-Plus 中，Mapper 接口负责定义
 * SQL 操作，而 {@link BaseMapper} 已经内置了常用的 CRUD 方法，所以这里无需手动编写 SQL。
 *
 * <p>登录流程用到的继承方法示例：
 * <ul>
 *   <li>{@code selectOne(Wrapper)}：按条件查询单条记录，返回 {@link UserDO}，
 *       用于登录时按用户名查询用户（见 {@code AuthServiceImpl#login}）。</li>
 *   <li>{@code selectList(Wrapper)} / {@code selectById(id)}：查询多条 / 按主键查询。</li>
 *   <li>{@code insert} / {@code updateById} / {@code deleteById}：增、改、删。</li>
 * </ul>
 *
 * <p>关键点：
 * <ul>
 *   <li>配合 {@code @MapperScan("com.documind.identity.dao.mapper")}（见 {@code DocumindApplication}）
 *       扫描本接口，由 MyBatis 在运行期为它生成动态代理实现，并注册为 Spring Bean。</li>
 *   <li>泛型参数 {@code UserDO} 告知 MyBatis-Plus 本接口操作的是哪张表（结合实体上的 {@code @TableName}）。</li>
 * </ul>
 */
public interface UserMapper extends BaseMapper<UserDO> {
}
