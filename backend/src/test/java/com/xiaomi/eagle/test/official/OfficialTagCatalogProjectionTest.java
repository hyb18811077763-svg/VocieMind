package com.xiaomi.eagle.test.official;
import com.xiaomi.eagle.entity.Tag;
import com.xiaomi.eagle.repository.TagRepository;
import com.xiaomi.eagle.official.OfficialNlpDtos;
import com.xiaomi.eagle.official.projection.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 正式三级评价对象必须关联到看板使用的四级极性标签，不能全部聚成 -1。 */
class OfficialTagCatalogProjectionTest {
    @Test void knownObjectAndPolarityResolveToTheActualLeafTag() {
        var repository = mock(TagRepository.class);
        var object = new Tag("包装保护", 3, 56L, "NONE");object.setId(60L);
        var leaf = new Tag("负向", 4, 60L, "NEGATIVE");leaf.setId(62L);
        when(repository.findAll()).thenReturn(List.of(object,leaf));
        var mapper = new OfficialEsDocumentMapper(new OfficialProjectionProperties(), repository);
        var task = ProjectionFixtures.doc("off:tag-test").tags(List.of(
                new OfficialNlpDtos.TagItem("包装保护",3,"NEGATIVE","销售服务/物流配送/包装保护"))).build();
        var tags = (List<Map<String,Object>>)mapper.sourceOf(task,1L).get("tags");
        assertEquals(62L,tags.get(0).get("tagId"));
        assertEquals(4,tags.get(0).get("level"));
        assertEquals("包装保护",tags.get(0).get("name"));
    }
    @Test void unknownOfficialTagsAreRetainedRatherThanInventingAnId() {
        var mapper = new OfficialEsDocumentMapper(new OfficialProjectionProperties());
        var task = ProjectionFixtures.doc("off:unknown-tag").tags(List.of(
                new OfficialNlpDtos.TagItem("自定义对象",3,"NEGATIVE","外部/自定义对象"))).build();
        var tags = (List<Map<String,Object>>)mapper.sourceOf(task,1L).get("tags");
        assertEquals(-1L,tags.get(0).get("tagId"));
        assertEquals("自定义对象",tags.get(0).get("name"));
    }
}
