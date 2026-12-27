/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 *
 *   SPDX-License-Identifier: Apache-2.0
 */

package org.seaborne.jena.srl.sys;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.jena.graph.Node;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.system.RiotChars;
import org.apache.jena.sparql.ARQConstants;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.expr.Expr;
import org.seaborne.jena.srl.Rule;
import org.seaborne.jena.srl.RuleSet;
import org.seaborne.jena.srl.RulesException;
import org.seaborne.jena.srl.lang.RuleBodyElement;
import org.seaborne.jena.srl.lang.RuleBodyElement.*;
import org.seaborne.jena.srl.lang.parser.SynAggregationAssignment;
import org.seaborne.jena.srl.tuples.Tuple;

/**
 * Rule well-formed conditions.
 * Variables defined before use.
 */
public class WellFormed {

    public static class NotWellFormedException extends RulesException {
        public NotWellFormedException(String message)                    { super(message); }
//        public NotWellFormedException(Throwable cause)                   { super(cause) ; }
//        public NotWellFormedException(String message, Throwable cause)   { super(message, cause) ; }
    }

    /**
     * Check whether a ruleset is well-formed.
     * This function throws {@link NotWellFormedException}
     * if a problem is detected.
     */
    public static void checkWellFormed(RuleSet ruleSet) {
        for ( Rule rule : ruleSet.getRules() ) {
            checkWellFormed(rule);
        }
    }

    /**
     * Check whether a rule is well-formed.
     * This function throws {@link NotWellFormedException}
     * if a problem is detected.
     */
    public static void checkWellFormed(Rule rule) {
        VarTracker tracker = new VarTracker();

        // Body
        checkRuleElements(tracker, rule.getBodyElements());

        // Use of blank nodes: the body must have localized blank nodes.
        checkLocalizedBnodes(rule.getBodyElements());

        // Head
        for ( Triple tripleTemplate : rule.getHeadTriples() ) {
            checkDefined(tracker, tripleTemplate.getSubject());
            checkDefined(tracker, tripleTemplate.getPredicate());
            checkDefined(tracker, tripleTemplate.getObject());
        }
        for ( Tuple tupleTemplate : rule.getHeadTuples() ) {
            for ( int i = 0 ; i < tupleTemplate.size() ; i++ ) {
                checkDefined(tracker, tupleTemplate.get(i));
            }
        }
    }

    // XXX Move to "Scope"?
    public static VarTracker analysis(Rule rule) {
        VarTracker tracker = new VarTracker();
        checkRuleElements(tracker, rule.getBodyElements());
        return tracker;
    }

    enum ElementLevel { TOP, INNER }

    // XXX better alignment the spec algorithm.
    // This is "inScope"
    // Refactor to have an "initial set" which ATM happens by careful (unclear) setup of the tracker.

    private static void checkRuleElements(VarTracker tracker, List<RuleBodyElement> elts) {
        checkRuleElementsLevel(tracker, elts, ElementLevel.TOP);
    }

    private static void checkRuleElementsLevel(VarTracker tracker, List<RuleBodyElement> elts, ElementLevel eltLevel) {
        for ( RuleBodyElement elt : elts ) {
            checkRuleElement(tracker, elt, eltLevel);
        }
    }

    /*
     * Check an element for both "variable in scope" and "variable already in use".
     */
    private static void checkRuleElement(VarTracker tracker, RuleBodyElement elt, ElementLevel eltLevel) {
        switch(elt) {
            case EltTriplePattern(Triple triplePattern) -> {
                checkNotInUse(tracker, triplePattern.getSubject());
                checkNotInUse(tracker, triplePattern.getPredicate());
                checkNotInUse(tracker, triplePattern.getObject());
                addVarInScope(tracker, triplePattern.getSubject());
                addVarInScope(tracker, triplePattern.getPredicate());
                addVarInScope(tracker, triplePattern.getObject());
            }
            case EltTuplePattern(Tuple tuplePattern) -> {
                for ( int i = 0 ; i < tuplePattern.size(); i++ ) {
                    checkNotInUse(tracker, tuplePattern.get(i));
                    addVarInScope(tracker, tuplePattern.get(i));
                }
            }
            case EltFilter(Expr condition) -> {
                processWellFormedExpr(tracker, condition);
            }
            case EltNegation(List<RuleBodyElement> innerBody, boolean grounded) -> {
                // Isolated tracker: initial variables Vin, initial in-use Uin.
                VarTracker innerTracker = tracker.copyOf();
                checkRuleElementsLevel(innerTracker, innerBody, ElementLevel.INNER);
                // A negation contributes nothing to inScope, so inScope(S,i) is Vin.
                accumulateInUse(tracker, innerTracker);
            }
            case EltAssignment(Var var, Expr expression) -> {
                processWellFormedExpr(tracker, expression);
                if ( tracker.inScope.contains(var) )
                    throw new NotWellFormedException("Assignment variable already defined: "+var);  // Assignment - Variable in-use
                if ( tracker.inUse.contains(var) )
                    throw new NotWellFormedException("Assignment variable already used: "+var);     // Variable has been used
                tracker.inScope.add(var);
            }
            case EltGroup(List<Var> groupKeys, List<RuleBodyElement> aggPattern, List<SynAggregationAssignment> aggAssignments) -> {
                if ( groupKeys == null )
                    groupKeys = List.of();

                // V0 : Initial set of variables.
                // Defined group keys.
                Set<Var> v0 = new HashSet<Var>();
                groupKeys.forEach(gk->{
                    // If and only if a group key is in the input,
                    // add it to the initial variables for looking at the pattern.
                    if ( tracker.inScope.contains(gk) )
                        v0.add(gk);
                });

                // U0 : Initial in-use variables for the pattern.
                Set<Var> u0 = new HashSet<Var>(tracker.inScope);
                u0.removeAll(groupKeys);
                u0.addAll(tracker.inUse);

                VarTracker innerTracker = new VarTracker();
                innerTracker.inScope.addAll(v0);
                innerTracker.inUse.addAll(u0);

                // Check inner pattern based on the innerTracker
                checkRuleElementsLevel(innerTracker, aggPattern, ElementLevel.INNER);

                // And now groupKeys must all be defined.
                if ( ! innerTracker.inScope.containsAll(groupKeys) ) {
                    // Calculate missing.
                    Set<Var> scopeMissing = new HashSet<>(groupKeys);
                    scopeMissing.removeAll(innerTracker.inScope);
                    throw new NotWellFormedException("Undefined group keys: "+scopeMissing);    // Undefined group key
                }

                // The aggregate assignment variables.
                // One aggregate can not use another aggregate's assignment variable.
                Set<Var> aggAssignVars = new HashSet<Var>();
                aggAssignments.forEach(agg->{
                    Var var = agg.aggAssignVar();

                    // Technically redundant for catching violations of
                    // well-formedness because innerTracker.inScope includes V0 but
                    // it gives a more focused error message.
                    if ( tracker.inScope.contains(var) )
                        throw new NotWellFormedException("Aggregation variable already defined in input: "+var);
                    // Technically redundant for catching violations of
                    // well-formedness because innerTracker.inUse includes U0 but
                    // it gives a more focused error message.
                    if ( tracker.inUse.contains(var) )
                        throw new NotWellFormedException("Aggregation variable already used in input: "+var);

                    if ( innerTracker.inScope.contains(var) )
                        throw new NotWellFormedException("Aggregation variable already defined in pattern: "+var);
                    if ( innerTracker.inUse.contains(var) )
                        throw new NotWellFormedException("Aggregation variable already used in pattern: "+var);

                    // Check expression against innerTracker
                    if ( agg.aggExpr() != null )
                        processWellFormedExpr(innerTracker, agg.aggExpr());
                    // Add if new; error if it already exists
                    if ( ! aggAssignVars.add(var) )
                        throw new NotWellFormedException("Aggregation variable assigned twice: "+var);
                });

                // Update top level tracker. Input, group keys and aggregate assignments.
                tracker.inScope.addAll(groupKeys);
                tracker.inScope.addAll(aggAssignVars);
                // Pattern variables that did not escape the group are marked as inUse.
                accumulateInUse(tracker, innerTracker);
            }
            case null -> { throw new RulesException("Null in rule body"); }
        }
//
//        switch(eltLevel) {
//            case TOP -> System.out.println(tracker);
//            case INNER -> System.out.println("Inner: "+tracker);
//        }
    }

    private static void checkDefined(VarTracker tracker, Node term) {
        if ( isBodyVar(term) ) {
            Var var = Var.alloc(term);
            if ( ! tracker.inScope.contains(var) ) {
                throw new NotWellFormedException("Variable in rule head not defined: "+var);
            }
            return;
        }
        if ( term != null && term.isTripleTerm() ) {
            Triple triple = term.getTriple();
            checkDefined(tracker, triple.getSubject());
            checkDefined(tracker, triple.getPredicate());
            checkDefined(tracker, triple.getObject());
        }
    }

    /**
     * Variables of an inner pattern (a negation body, or a group pattern) that are
     * not in scope after the element are "in use": the name is no longer available.
     */
    private static void accumulateInUse(VarTracker tracker, VarTracker innerTracker) {
        Set<Var> used = new HashSet<>(innerTracker.inScope);
        used.addAll(innerTracker.inUse);
        used.removeAll(tracker.inScope);
        tracker.inUse.addAll(used);
    }

    private static void addVarInScope(VarTracker tracker, Node node) {
        if ( isBodyVar(node) ) {
            tracker.inScope.add(Var.alloc(node));
            return;
        }
        if ( node != null && node.isTripleTerm() ) {
            Triple triple = node.getTriple();
            addVarInScope(tracker, triple.getSubject());
            addVarInScope(tracker, triple.getPredicate());
            addVarInScope(tracker, triple.getObject());
        }
    }

    /** A variable that is in use can not be reused by a pattern. */
    private static void checkNotInUse(VarTracker tracker, Node term) {
        if ( isBodyVar(term) ) {
            Var var = Var.alloc(term);
            if ( ! isBNodeVar(var) ) {
                if ( tracker.inUse.contains(var) )
                    throw new NotWellFormedException("Variable already in use: "+var);
            }
            return;
        }
        if ( term != null && term.isTripleTerm() ) {
            Triple triple = term.getTriple();
            checkNotInUse(tracker, triple.getSubject());
            checkNotInUse(tracker, triple.getPredicate());
            checkNotInUse(tracker, triple.getObject());
        }
    }

    private static void processWellFormedExpr(VarTracker tracker, Expr condition) {
        Set<Var> vars = condition.getVarsMentioned();
        for ( Var var : vars ) {
            //tracker.bodyMentioned.add(var);
            if ( ! tracker.inScope.contains(var) )
                throw new NotWellFormedException("Expression variable not defined: "+var);
        }
    }

    // ---- Use of blank nodes.
    //
    // A triple pattern block is a maximal run of adjacent triple pattern
    // elements in a sequence of rule elements. A sequence has "localized blank
    // nodes" if no blank node occurs in more than one triple pattern block of
    // tpBlocks(S), counting the blocks of every inner sequence of rule elements
    // at any depth of nesting.
    //
    // A blank node from a short-hand syntax form, "[ ... ]" or "( ... )",
    // expands to adjacent triple patterns, so it occurs in only one triple
    // pattern block and these forms never prevent localization.

    /**
     * Check that the blank nodes of a sequence of rule elements are localized.
     * This function throws {@link NotWellFormedException}
     * if a blank node occurs in more than one triple pattern block.
     */
    private static void checkLocalizedBnodes(List<RuleBodyElement> elts) {
        // This could be checking while accumulating a single set.
        // Accumulate current block, at end, put in accumuator.
        TpBlocks acc = new TpBlocks();
        calcTriplePatternBlocks(elts, acc);
        acc.endBlock();
        // A blank node already recorded for an earlier block occurs twice.
        Set<Node> seen = new HashSet<>();
        for ( Set<Node> block : acc.blocks ) {
            for ( Node bnode : block ) {
                if ( ! seen.add(bnode) )
                    throw new NotWellFormedException("Blank node in more than one triple pattern block: "+bnode);
            }
        }
    }

    /**
     * Calculate the triple pattern blocks of a sequence of rule elements,
     * including the blocks of the negation element body of each negation element
     * and of the group pattern of each group element, at any depth of nesting.
     * <p>
     * The caller must call {@link TpBlocks#endBlock} to close a block that ends
     * the outermost sequence.
     */
    private static void calcTriplePatternBlocks(List<RuleBodyElement> elts, TpBlocks acc) {
        for ( RuleBodyElement elt : elts ) {
            switch(elt) {
                case EltTriplePattern(Triple triplePattern) -> {
                    acc.addTriplePattern(triplePattern);
                }
                // Any rule element that is not a triple pattern element ends the
                // triple pattern block before it.
                // A tuple pattern element is not a triple pattern element.
                case EltTuplePattern(Tuple tuplePattern) -> {
                    acc.endBlock();
                }
                // Filter and assignment elements do not contain triple pattern elements.
                case EltFilter(Expr condition) -> {
                    acc.endBlock();
                }
                case EltAssignment(Var var, Expr expression) -> {
                    acc.endBlock();
                }
                // A negation element and a group element each contain a sequence
                // of rule elements with triple pattern blocks of its own.
                case EltNegation(List<RuleBodyElement> innerBody, boolean grounded) -> {
                    acc.endBlock();
                    calcTriplePatternBlocks(innerBody, acc);
                    acc.endBlock();
                }
                case EltGroup(List<Var> groupKeys, List<RuleBodyElement> aggPattern, List<SynAggregationAssignment> aggAssignments) -> {
                    acc.endBlock();
                    calcTriplePatternBlocks(aggPattern, acc);
                    acc.endBlock();
                }
                case null -> { throw new RulesException("Null in rule body"); }
            }
        }
    }

    // XXX Consolidate into ARQ
    /**
     * Is this node a blank node variable?
     * <p>
     * The parser maps a blank node of a rule body to a variable
     * ({@code LabelToNodeMap.createVarMap}) whose name starts with
     * {@link ARQConstants#allocParserAnonVars} and is "??digits"
     * Note also {@link ARQConstants.allocPathVariables}.
     */
    private static boolean isBNodeVar(Node node) {
        if ( ! Var.isVar(node) )
            return false;
        return isBNodeVar(Var.alloc(node));
    }

    private static boolean isBNodeVar(Var varNode) {
        String name = varNode.getVarName();

        String markerAllocVar = ARQConstants.allocParserAnonVars;
        if ( ! name.startsWith(markerAllocVar) ) {
            // Not "??..."
            return false;
        }

        // Variable from a path
        String markerPathVar = ARQConstants.allocPathVariables;
        if ( name.startsWith(markerPathVar) )
            // "??P..."
            return false;

        // ??digits
        for ( int i = markerAllocVar.length() ; i < name.length() ; i++ ) {
            char ch = name.charAt(i);
            if ( ! RiotChars.isDigit(ch) )
                return false;
        }
        return true;
    }

    /**
     * Is this a real variable?
     * This includes implicit variables from paths.
     * This excludes blank node variables.
     */
    private static boolean isBodyVar(Node node) {
        if ( ! Var.isVar(node) )
            return false;
        return ! isBNodeVar(Var.alloc(node));

    }

    /**
     * Is this node a blank node of a variable from a blank node in a rule body?
     * <p>
     * The parser maps a blank node of a rule body to a variable
     * ({@code LabelToNodeMap.createVarMap}) whose name starts with
     * {@link ARQConstants#allocParserAnonVars}. Path expansion also allocates
     * variables with  {@link ARQConstants#allocPathVariables};
     * those are variables, not blank nodes.
     */
    private static boolean isBNode(Node node) {
        if ( node == null )
            return false;
        if ( node.isBlank() )
            return true;
        if ( isBNodeVar(node) )
            return true;
        return false;
    }

    /** Collect the blank nodes of a node, including those inside a triple term. */
    private static void accBNodes(Set<Node> acc, Node node) {
        if ( node == null )
            return;
        if ( isBNode(node) ) {
            acc.add(node);
            return;
        }
        if ( node.isTripleTerm() ) {
            Triple triple = node.getTriple();
            accBNodes(acc, triple.getSubject());
            accBNodes(acc, triple.getPredicate());
            accBNodes(acc, triple.getObject());
        }
    }

    /**
     * The triple pattern blocks found so far, in left-to-right order.
     * Only the blank nodes of a block are needed, so each block is recorded as
     * the set of blank nodes occurring in it.
     */
    private static class TpBlocks {
        final List<Set<Node>> blocks = new ArrayList<>();
        // The triple pattern block being accumulated; null if not in a block.
        private Set<Node> tpBlock = null;

        void addTriplePattern(Triple triplePattern) {
            if ( tpBlock == null )
                tpBlock = new HashSet<>();
            accBNodes(tpBlock, triplePattern.getSubject());
            accBNodes(tpBlock, triplePattern.getPredicate());
            accBNodes(tpBlock, triplePattern.getObject());
        }

        /** End the triple pattern block being accumulated, if there is one. */
        void endBlock() {
            if ( tpBlock != null ) {
                blocks.add(tpBlock);
                tpBlock = null;
            }
        }
    }

    /**
     * State for tracking variables: the variables in scope (set by a pattern match
     * or an assignment), and the variables in use (mentioned in an inner pattern
     * but not in scope outside it, so the name is not available for reuse).
     */
    private static class VarTracker {
        // These are mutable.
        final Set<Var> inScope;
        final Set<Var> inUse;

        VarTracker() {
            inScope = new HashSet<>();
            inUse = new HashSet<>();

        }

        private VarTracker(VarTracker other) {
            inScope = new HashSet<>(other.inScope);
            inUse = new HashSet<>(other.inUse);
        }

        VarTracker copyOf() {
            return new VarTracker(this);
        }

        @Override
        public String toString() {
            return "VarTracker: inScope="+inScope+", inUse="+inUse;
        }
    }
}
