package com.catalyst.terminal.model.funnel;

import java.time.LocalDate;
import java.util.List;

public record SwingBacktestRequest(
        LocalDate fromDate,
        LocalDate toDate,
        List<String> symbols
) {}

