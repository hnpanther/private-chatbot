package com.hnp.privatechatbot.repository;

import com.hnp.privatechatbot.entity.DataReportRun;
import com.hnp.privatechatbot.util.TextSearch;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;

/** Data access for {@link DataReportRun} audit entries. */
public interface DataReportRunRepository extends JpaRepository<DataReportRun, Long>,
        JpaSpecificationExecutor<DataReportRun> {

    /** Newest runs whose report, user or chatbot matches the search text. */
    default Page<DataReportRun> search(String query, Pageable page) {
        return findAll((root, criteria, cb) -> TextSearch.matches(cb, query, List.of(root.get("reportTitle"),
                        root.get("username"), cb.coalesce(root.get("chatbotName"), ""))),
                PageRequest.of(page.getPageNumber(), page.getPageSize(), Sort.by(Sort.Direction.DESC, "createdAt", "id")));
    }
}
