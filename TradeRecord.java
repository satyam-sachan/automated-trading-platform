package com.satyam.trading2.datamodel;

import lombok.AllArgsConstructor;
import lombok.Data;

import javax.persistence.*;
@Data
@AllArgsConstructor
public class TradeRecord {
    private String  instrument;
    private String  strategyName;
    private double  entryPrice;
    private double  exitPrice;
    private int     quantity;
    private double  pnl;
    private long  timestamp; // When the trade was closed

}
