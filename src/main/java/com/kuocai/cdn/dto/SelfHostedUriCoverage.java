package com.kuocai.cdn.dto;
import lombok.Data;
import java.util.List;
@Data public class SelfHostedUriCoverage {
    private String epoch;private Long fromOffset;private Long toOffset;private Long coverageStart;private Long coverageEnd;private List<String> domains;
}
