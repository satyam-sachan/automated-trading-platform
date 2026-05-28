package com.satyam.trading2.controller;


import com.satyam.trading2.config.KiteAuthService;
import com.satyam.trading2.config.KiteConfig;
import com.satyam.trading2.datamodel.Position;
import com.satyam.trading2.datamodel.Trade;
import com.satyam.trading2.domain.service.PositionManager;
import com.satyam.trading2.service.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@Controller
public class DashboardController {


    @Autowired
    private PositionManager positionManager;

    @Value("${trading.paper.mode:false}")
    private boolean paperMode;

    @Value("${trading.watchlist:NSE:RELIANCE}")
    private String watchlist;

    @Value("${trading.capital.total:1200000}")
    private double totalCapital;

    // ═══════════════════════════════════════════════════════════════════════
    //  MAIN DASHBOARD
    // ═══════════════════════════════════════════════════════════════════════

    @GetMapping("/")
    public String dashboard(Model model) {

        model.addAttribute("authenticated", true);
        model.addAttribute("paperMode", true);


        // 🔥 Positions - Using PositionManager directly
        int openPositions = positionManager.getOpenPositionCount();
        model.addAttribute("openPositions", openPositions);

        // Get unique symbols from all open positions
        Set<String> openInstruments = new HashSet<>();
        for (Position p : positionManager.getAllOpenPositions()) {
            openInstruments.add(p.getSymbol());
        }
        model.addAttribute("openInstruments", openInstruments);

        // 🔥 Dummy values (until wired properly)
        model.addAttribute("authenticated", true);
        model.addAttribute("paperMode", true);
        model.addAttribute("regime", "BULL");

        return "dashboard";
    }



}
