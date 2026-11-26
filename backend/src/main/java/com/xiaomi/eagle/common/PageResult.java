package com.xiaomi.eagle.common;

import lombok.AllArgsConstructor;
import lombok.Getter;
import org.springframework.data.domain.Page;

import java.util.List;
import java.util.function.Function;

/** 统一分页结果。 */
@Getter
@AllArgsConstructor
public class PageResult<T> {

    private final List<T> records;
    private final long total;
    private final int page;
    private final int size;
    private final int pages;

    public static <T> PageResult<T> of(Page<T> page) {
        return new PageResult<>(page.getContent(), page.getTotalElements(),
                page.getNumber() + 1, page.getSize(), page.getTotalPages());
    }

    public static <E, T> PageResult<T> of(Page<E> page, Function<E, T> mapper) {
        return new PageResult<>(page.getContent().stream().map(mapper).toList(),
                page.getTotalElements(), page.getNumber() + 1, page.getSize(), page.getTotalPages());
    }

    public static <T> PageResult<T> of(List<T> records, long total, int page, int size) {
        int pages = size <= 0 ? 0 : (int) Math.ceil(total * 1.0 / size);
        return new PageResult<>(records, total, page, size, pages);
    }
}
