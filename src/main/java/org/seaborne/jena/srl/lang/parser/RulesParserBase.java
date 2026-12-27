/*
TDevShaclrules * Licensed to the Apache Software Foundation (ASF) under one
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

package org.seaborne.jena.srl.lang.parser;

import static java.util.Objects.requireNonNull;

import java.util.*;

import org.apache.jena.atlas.AtlasException;
import org.apache.jena.atlas.lib.EscapeStr;
import org.apache.jena.atlas.lib.InternalErrorException;
import org.apache.jena.atlas.lib.NotImplemented;
import org.apache.jena.atlas.lib.Pair;
import org.apache.jena.atlas.logging.FmtLog;
import org.apache.jena.datatypes.RDFDatatype;
import org.apache.jena.datatypes.TypeMapper;
import org.apache.jena.graph.Node;
import org.apache.jena.graph.NodeFactory;
import org.apache.jena.graph.TextDirection;
import org.apache.jena.graph.Triple;
import org.apache.jena.riot.lang.LangParserBase;
import org.apache.jena.sparql.ARQConstants;
import org.apache.jena.sparql.ARQInternalErrorException;
import org.apache.jena.sparql.core.Var;
import org.apache.jena.sparql.core.VarAlloc;
import org.apache.jena.sparql.expr.*;
import org.apache.jena.sparql.lang.LabelToNodeMap;
import org.apache.jena.sparql.path.P_Link;
import org.apache.jena.sparql.path.Path;
import org.apache.jena.vocabulary.RDF;
import org.seaborne.jena.srl.Rule;
import org.seaborne.jena.srl.RulesException;
import org.seaborne.jena.srl.SRLParser;
import org.seaborne.jena.srl.lang.RuleBodyElement;
import org.seaborne.jena.srl.lang.RuleHeadElement;
import org.seaborne.jena.srl.tuples.Tuple;
import org.slf4j.Logger;

public class RulesParserBase extends LangParserBase {

    private List<Rule> rules = new ArrayList<>();
    private List<Triple> data = new ArrayList<>();
    private List<Tuple> tupleData = new ArrayList<>();

    private LinkedHashSet<String> imports = new LinkedHashSet<>();

    private LinkedHashSet<String> transitiveProperties = new LinkedHashSet<>();
    private LinkedHashSet<String> symmetricProperties = new LinkedHashSet<>();
    private LinkedHashSet<Pair<String, String>> inverseProperties = new LinkedHashSet<>();

    public List<Rule> getRules() { return rules; }
    public List<Triple> getData() { return data; }
    public List<Tuple> getTupleData() { return tupleData; }

    public Set<String> getImports() { return imports; }
    public Set<String> getTransitiveProperties() { return transitiveProperties; }
    public Set<String> getSymmetricProperties() { return symmetricProperties; }
    public Set<Pair<String, String>> getInverseProperties() { return inverseProperties; }

    private boolean seenBaseIRI = false;
    public String getBaseIRI() {
        if ( seenBaseIRI )
            return super.profile.getBaseURI();
        return null;
    }

    @Override
    protected void setBase(String baseStr, int line, int column) {
        // Remember the parser has seen BASE.
        seenBaseIRI = true;
        // This will resolve the base.
        super.setBase(baseStr, line, column);
    }

    private static boolean DEBUG = false;
    public static void debug(boolean setting) {
        DEBUG = setting;
    }

    private static void debug(String fmt, int line, int column, Object...args) {
        if ( DEBUG ) {
            String posn = String.format("[%2d, %2d] ", line, column);
            System.out.print(posn);
            String msg = String.format(fmt, args);
            System.out.println(msg);
        }
    }

    // ---- Parser state.

    enum BuildState { NONE, OUTER, DATA, TUPLE_DATA, RULE, HEAD, BODY, NOT_INNER, GROUP_INNER };
    protected BuildState state = BuildState.OUTER;

    // URI for the current rule.
    private String ruleURI = null;

    // These 2 accumulators are allocated then handed over to the AST object.
    private List<RuleHeadElement> headAcc = null;
    // Used while parsing the body.
    private List<RuleBodyElement> bodyAcc = null;
    // Used while parsing a negation pattern
    private List<RuleBodyElement> innerNegationAcc = null;
    // Used while parsing a group pattern
    private List<RuleBodyElement> innerGroupAcc = null;

    // Used to accumulate nodes for a tuple.
    private final List<Node> tupleArgs = new ArrayList<>();

    // The whole body is "WHERE GROUND"
    private boolean isGroundedRule;

    // The current rule element is "NOT GROUND"
    private boolean isGroundedNegation;

    // Internal. The rule builder will calculate these.
    // We could give them to the builder if there is a way to also have them not set (API built, RDF Graph).
    private boolean hasNegation;
    private boolean hasAssignment;
    private boolean hasAggregation;

    // Blank nodes: allocation uses activeLabelMap.
    // There are 3 cases.
    // Data block: blank nodes are concrete terms that go in the inference data.
    // Rule head template: blank nodes are generated for every template instantiation.
    // Rule body: blank nodes are variables.

    //
    private final LabelToNodeMap bNodeLabelsData = LabelToNodeMap.createBNodeMap();

    // set and restored in start/finish for data, head and body.
    protected LabelToNodeMap activeLabelMap = null;

    private void clearState() {
        headAcc = null;
        bodyAcc = null;
        hasNegation = false;
        hasAssignment = false;
        hasAggregation = false;
        isGroundedRule = false;
        isGroundedNegation = false;
    }

    // ----

    protected void startRules() {
        state = BuildState.OUTER;
    }

    protected void finishRules() {
        Logger log = SRLParser.parserLogger;

        if ( state != BuildState.OUTER )
            throwInternalStateException("finishRuleSet: Unfinished rule?");
        state = BuildState.NONE;

        if ( !transitiveProperties.isEmpty()) {
            FmtLog.warn(log, "TRANSITIVE properties declared : %d", transitiveProperties.size());
        }
        if ( !symmetricProperties.isEmpty()) {
            FmtLog.warn(log, "SYMMETRIC properties declared : %d", symmetricProperties.size());
        }
        if ( !inverseProperties.isEmpty()) {
            FmtLog.warn(log, "INVERSE properties declared : %d", inverseProperties.size());
        }
    }

    protected void startRule(String uri, int line, int column) {
        if ( state != BuildState.OUTER )
            throwInternalStateException("startHead: Already in a rule");
        if ( bodyAcc != null )
            throwInternalStateException("startHead: Already in a rule");
        if ( headAcc != null )
            throwInternalStateException("startHead: Already in a rule");

        ruleURI = uri;
        headAcc = new ArrayList<>();
        bodyAcc = new ArrayList<>();
        state = BuildState.RULE;
    }

    protected void setGroundedRule(int line, int column) {
        this.isGroundedRule = true;
    }

    @Override
    protected void declareVersion(String version, int line, int column) {
        super.declareVersion(version, line, column);
    }

    protected void finishRule(int line, int column) {
        if ( headAcc == null )
            throwInternalStateException("Null head");
        if ( bodyAcc == null )
            throwInternalStateException("Null body");

        Rule rule = Rule.newBuilder()
                .ruleIdentifier(ruleURI)
                .addBodyElements(bodyAcc)
                .addHeadElements(headAcc)
                .groundedRule(isGroundedRule)
                .build();
        rules.add(rule);
        clearState();
        // Data is accumulative through the parser run.
        state = BuildState.OUTER;
    }

    protected void startHead(int line, int column) {
        debug("startHead", line, column);
        state = BuildState.HEAD;
        activeLabelMap = LabelToNodeMap.createBNodeMap();
    }

    protected void finishHead(int line, int column) {
        debug("finishHead", line, column);
        state = BuildState.NONE;
        activeLabelMap = null;
    }

    protected void startBody(int line, int column) {
        debug("startBody", line, column);
        state = BuildState.BODY;
        bodyAcc = new ArrayList<>();
        // New each rules.
        activeLabelMap = LabelToNodeMap.createVarMap();
    }

    protected void finishBody(int line, int column) {
        debug("finishBody", line, column);
        state = BuildState.RULE;
        activeLabelMap = null;
    }

    protected void startBodyBasic(int line, int column) {
        debug("startBodyBasic", line, column);
        state = BuildState.NOT_INNER;
    }

    protected void finishBodyBasic(int line, int column) {
        debug("finishBodyBasic", line, column);
        state = BuildState.BODY;
    }

    protected void startGroupPattern(int line, int column) {
        debug("startGroupPattern", line, column);
        state = BuildState.GROUP_INNER;
    }

    protected void finishGroupPattern(int line, int column) {
        debug("finishGroupPattern", line, column);
        state = BuildState.BODY;
    }

    // Allows variables. Paths expand by the parser (??)
    protected void startTriplesBlock(int line, int column) {
        debug("startTriplesBlock", line, column);
    }

    protected void finishTriplesBlock(int line, int column) {
        debug("finishTriplesBlock", line, column);
    }

    // Allows variables. Used for head.
    protected void startTriplesTemplate(int line, int column) {
        debug("startTriplesTemplate", line, column);
    }

    protected void finishTriplesTemplate(int line, int column) {
        debug("finishTriplesTemplate", line, column);
        // finishHead did the work.
    }

    // ---- Tuples

    protected void startTuple(int line, int column) {
        debug("startTuple", line, column);
    }

    protected void tupleDataArg(Node n, int line, int column) {
        tupleArgs.add(n);
    }

    protected void tupleArg(Node n, int line, int column) {
        tupleArgs.add(n);
    }

    protected void finishTuple(int line, int column) {
        debug("finishTuple", line, column);
        Tuple tuple = Tuple.create(tupleArgs);
        emitTuple(tuple, line, column);
        tupleArgs.clear();
    }

    // ---- Tuples

    // No variables, no paths
    protected void startData(int line, int column) {
        debug("startData", line, column);
        state = BuildState.DATA;
        activeLabelMap = bNodeLabelsData;
    }

    protected void finishData(int line, int column) {
        debug("finishData", line, column);
        state = BuildState.OUTER;
        activeLabelMap = null;
    }

    protected void startTupleDataBlock(int line, int column) {
        debug("startTupleData", line, column);
        state = BuildState.TUPLE_DATA;
        activeLabelMap = bNodeLabelsData;
    }

    protected void finishTupleDataBlock(int line, int column) {
        debug("finishTupleData", line, column);
        state = BuildState.OUTER;
        activeLabelMap = null;
    }

    protected void startDataTuple(int line, int column) {
        debug("startDataTuple", line, column);
        if ( state != BuildState.TUPLE_DATA )
            throwInternalStateException("Data tuples when in state "+state);
    }

    protected void finishDataTuple(int line, int column) {
        debug("finishDataTuple", line, column);
        Tuple tuple = Tuple.create(tupleArgs);
        emitDataTuple(tuple, line, column);
        tupleArgs.clear();
    }

    protected void startNegation(int line, int column) {
        debug("startNegation", line, column);
        state = BuildState.NOT_INNER;
        hasNegation = true;
        innerNegationAcc = new ArrayList<>();
    }

    protected void setGroundedNegation(int line, int column) {
        // Cleared in addRuleElement(List<RuleBodyElement> inner)
        this.isGroundedNegation = true;
    }

    protected void finishNegation(int line, int column) {
        debug("finishNegation", line, column);
        state = BuildState.BODY;
    }

    // ---- Aggregates

    protected void startAggregate(int line, int column) {
        debug("startAggregate", line, column);
        aggAssignments = new ArrayList<>();
        hasAggregation = true;
        innerGroupAcc = new ArrayList<>();
    }

    // The components of a group/aggregate
    private List<Var> groupVars = null;
    //private List<RuleBodyElement> aggBodyAcc = null;
    private List<SynAggregationAssignment> aggAssignments = null;
    private Expr aggExpr = null;

    protected void emitGroupVars(List<Var> listGroupVars, int beginLine, int beginColumn) {
        groupVars = listGroupVars;
    }

    // Map to the symbol, for the aggregation function
    protected SynAggregationFunction createAggregationFunctionCount(Var var, boolean distinct, int line, int column) {
        aggExpr = (var == null) ? null : new ExprVar(var);
        return distinct ? SynAggregationFunction.COUNT_DISTINCT : SynAggregationFunction.COUNT;
    }

    protected SynAggregationFunction createAggregationFunctionMin(Var var, int line, int column) {
        aggExpr = new ExprVar(var);
        return SynAggregationFunction.MIN;
    }

    protected SynAggregationFunction createAggregationFunctionMax(Var var, int line, int column) {
        aggExpr = new ExprVar(var);
        return SynAggregationFunction.MAX;
    }

    protected SynAggregationFunction createAggregationFunctionSum(Var var, int line, int column) {
        aggExpr = new ExprVar(var);
        return SynAggregationFunction.SUM;
    }

    // Combine the output variable with the aggregation function to get a aggregation assignment.
    protected void emitAggregationAssignment(Var aggVar, SynAggregationFunction aggFunction, int line, int column) {
        aggAssignments.add(new SynAggregationAssignment(aggVar, aggExpr, aggFunction));
    }

    protected void emitAggregate(int line, int column) {
        // groupVars
        // innerBodyAcc
        // aggregate assignments
        addBodyEltAggregate(groupVars, innerGroupAcc, aggAssignments);
    }

    protected void finishAggregate(int line, int column) {
        // Clear /reset state
        groupVars = null;
        aggAssignments = null;
        aggExpr = null;
        debug("startAggregate", line, column);
    }

    // ----

    private void addHeadEltTriple(Triple tripleTemplate) {
        requireNonNull(tripleTemplate);
        headAcc.add(new RuleHeadElement.EltTripleTemplate(tripleTemplate));
    }

    private void addHeadEltTuple(Tuple tuple) {
        requireNonNull(tuple);
        headAcc.add(new RuleHeadElement.EltTupleTemplate(tuple));
    }

    private void addToBody(RuleBodyElement ruleElt) {
        requireNonNull(ruleElt);
        switch(state) {
            case BODY        -> bodyAcc.add(ruleElt);
            case NOT_INNER   -> innerNegationAcc.add(ruleElt);
            case GROUP_INNER -> innerGroupAcc.add(ruleElt);
            default ->
                throwInternalStateException("Rule element emitted when in state "+state);
        }
    }

    // Triple pattern.
    private void addBodyEltTriple(Triple triplePattern) {
        requireNonNull(triplePattern);
        addToBody(new RuleBodyElement.EltTriplePattern(triplePattern));
    }

    // Tuple pattern.
    private void addBodyEltTuple(Tuple tuplePattern) {
        requireNonNull(tuplePattern);
        addToBody(new RuleBodyElement.EltTuplePattern(tuplePattern));
    }

    // Condition
    private void addBodyEltCondition(Expr expression) {
        requireNonNull(expression);
        addToBody(new RuleBodyElement.EltFilter(expression));
    }

    // Negation
    private void addBodyEltNegation(List<RuleBodyElement> inner) {
        requireNonNull(inner);
        RuleBodyElement rElt = new RuleBodyElement.EltNegation(inner, isGroundedNegation);
        addToBody(rElt);
        isGroundedNegation = false;
    }

    // Assignment
    private void addBodyEltAssignment(Var var, Expr expression) {
        requireNonNull(var);
        requireNonNull(expression);
        addToBody(new RuleBodyElement.EltAssignment(var, expression));
        hasAssignment = true;
    }

    // Aggregate
    private void addBodyEltAggregate(List<Var> groupKeys, List<RuleBodyElement> aggPattern, List<SynAggregationAssignment> aggAssignments) {
    // Group keys can be null
        requireNonNull(aggPattern);
        requireNonNull(aggAssignments);
        addToBody(new RuleBodyElement.EltGroup(groupVars, innerGroupAcc, aggAssignments));
        hasAggregation = true;
    }

    // Skolem blank nodes : <_:LABEL>
//    private static boolean skolomizedBNodes = ARQ.isTrue(ARQ.constantBNodeLabels);
//
//    @Override
//    protected String resolveQuotedIRI(String iriStr, int line, int column) {
//        // Has <> at this point.
//        if ( RiotLib.isBNodeIRI(iriStr) )
//            return iriStr;
//        return super.resolveQuotedIRI(iriStr, line, column);
//    }
//
//    @Override
//    protected Node createURI(String iriStr, int line, int column) {
//        if ( state == BuildState.DATA || state == BuildState.TUPLE_DATA ) {
//            // In DATA{} and TUPLES{}, allow "_:B" IRIs for explicit blank node labels.
//            if ( skolomizedBNodes && RiotLib.isBNodeIRI(iriStr) )
//                return RiotLib.createIRIorBNode(iriStr);
//        }
//        return super.createURI(iriStr, line, column);
//    }

    // ---- Blank nodes

    // Unlabelled bNode.
    @Override
    protected Node createBNode(int line, int column) {
        return activeLabelMap.allocNode();
    }

    // Labelled bNode.
    @Override
    protected Node createBNode(String label, int line, int column) {
        return activeLabelMap.asNode(label);
    }

    // ---- Paths nodes: XXX reset across rules?

    // The SRL does not change pattern blank nodes to variables.
    // Paths do require variable allocation.

    private VarAlloc pathVarAlloc = new VarAlloc(ARQConstants.allocPathVariables);

    // So that triples are in the order written, we need to collect triples for
    // compound structures like predicate object lists [...] and collections (...)
    // which generate a blank node to be the object of an earlier triple.

    // Stack gathering lists.
    private Deque<List<ParsedTriple>> gathered = new ArrayDeque<>();
    private List<ParsedTriple> currentCollector = null;
    private int gathering = 0;

    private final boolean debugGather = false;

    private record ParsedTriple(Node s, Node p, Node o, int line, int column) {}

    protected void StartGather() {
        if ( debugGather )
            System.out.println("["+gathering+"] StartGather");
        currentCollector = new ArrayList<>();
        gathered.addLast(currentCollector);
        gathering++;
    }

    protected void StopGather() {
        if ( debugGather )
            System.out.println("["+gathering+"] StopGather");
        gathering--;
    }

    protected void FlushGather() {
        if ( debugGather )
            System.out.println("["+gathering+"] FlushGather");
        if ( gathering == 0 ) {
            if ( debugGather )
                System.out.println("To: accTriple: "+gathered);
            currentCollector.forEach(parsed->
                accTriple(parsed.s(), parsed.p(), parsed.o(), parsed.line(), parsed.column())
            );
            gathered.removeLast();
            currentCollector = gathered.peekLast();
        } else {
            List<ParsedTriple> x = currentCollector;
            if ( debugGather )
                System.out.println("To: prevCollector: "+x);
            gathered.removeLast();
            currentCollector = gathered.peekLast();
            x.forEach(parsed->currentCollector.add(parsed));
        }
    }

    protected void emitTriple(Node s, Node p, Path path, Node o, int line, int column) {
        debug("emitTriple/path", line, column);
        if ( p != null && path != null ) {
            String str = ParserLib.formatMessage("emitTriple : Both property and path are set", line, column);
            throw new InternalErrorException(str);
        }

        if ( p != null ) {
            emitTriple(s, p, o, line, column);
            return;
        }
        PathExpand.pathExpand(pathVarAlloc, s, path, o, (_s,_p,_o)->emitTriple(_s, _p, _o, line, column));
    }

    @Override
    protected void emitTriple(Node s, Node p, Node o, int line, int column) {
        debug("emitTriple", line, column);

        if ( gathering > 0 ) {
            if ( debugGather )
                System.out.println ("Gather["+gathering+"] : "+new ParsedTriple(s, p, o, line, column));
            currentCollector.add(0, new ParsedTriple(s, p, o, line, column));
            return;
        }

        if ( debugGather )
                System.out.println("No Gather: "+new ParsedTriple(s, p, o, line, column));
        accTriple(s, p, o, line, column);
    }

    // Pattern list
    // Gathering -- add to end of the list
    protected void emitTripleList(Node s, Node p, Node o, int line, int column) {
        if ( currentCollector == null )
            accTriple(s, p, o, line, column);
        else
            currentCollector.add(new ParsedTriple(s, p, o, line, column));
    }

    protected void emitTuple(Tuple tuple, int line, int column) {
        debug("emitTuple", line, column);
        switch(state) {
            case HEAD -> addHeadEltTuple(tuple);
            case BODY -> addBodyEltTuple(tuple);
            case NOT_INNER -> innerNegationAcc.addLast(new RuleBodyElement.EltTuplePattern(tuple));
            case GROUP_INNER -> innerGroupAcc.addLast(new RuleBodyElement.EltTuplePattern(tuple));
            default -> throw new IllegalArgumentException("Unexpected value: " + state);
        }
    }

    protected void emitDataTuple(Tuple tuple, int line, int column) {
        debug("emitDataTuple", line, column);
        accDataTuple(tuple, line, column);
    }

    protected void emitNegation(int line, int column) {
        addBodyEltNegation(innerNegationAcc);
        innerNegationAcc = null;
    }

    protected void emitFilterExpr(Expr expr, int line, int column) {
        debug("emitFilterExpr", line, column);
        addBodyEltCondition(expr);
    }

    protected void emitAssignment(Var var, Expr expr, int line, int column) {
        debug("emitAssignment", line, column);
        addBodyEltAssignment(var, expr);
    }

    // << x y z >>
    @Override
    protected Node emitTripleReifier(Node reifierId, Node s, Node p, Node o, int line, int column) {
        //Node tripleTerm = NodeFactory.createTripleTerm(s, p, o);
        Node tripleTerm = createTripleTerm(s, p, o, line, column);
        if ( reifierId == null )
            reifierId = createBNode(line, column);
        accTriple(s, p, o, line, column);
        accTriple(reifierId, RDF.Nodes.reifies, tripleTerm, line, column);
        return reifierId;
    }

    @Override
    protected Node createTripleTerm(Node s, Node p, Node o, int line, int column) {
        // Allow variables.
        Node tripleTerm = NodeFactory.createTripleTerm(s, p, o);
        return tripleTerm;
    }

    protected void transitiveProperty(String iriStr) {
        if ( true )
            throw new NotImplemented("TRANSITIVE");
        // Add once.
        addOnce(transitiveProperties, iriStr);
    }

    protected void symmetricProperty(String iriStr) {
        if ( true )
            throw new NotImplemented("SYMMETRIC");
        addOnce(symmetricProperties, iriStr);
    }

    protected void inverseProperties(String iriStr1, String iriStr2) {
        if ( true )
            throw new NotImplemented("INVERSE");
        addOnce(inverseProperties, Pair.create(iriStr1,  iriStr2));
    }

    private <X> void addOnce(LinkedHashSet<X> holder, X item) {
        holder.add(item);
    }

    protected void declareImport(String iri) {
        imports.add(iri);
    }

    // --

    protected RulesException createParseException(String msg, int line, int column) {
        // XXX ParserLib/formatMessage
        return new SRLParseException(msg, line, column);
    }

    protected void throwInternalStateException(String msg) {
        throw new IllegalStateException(msg);
    }

    private void accTriple(Node s, Node p , Node o, int line, int column) {
        Triple triple = Triple.create(s, p, o);
        if ( debugGather )
            System.out.println("accTriple: "+triple);

        switch(state) {
            case HEAD -> addHeadEltTriple(triple);
            case BODY -> addBodyEltTriple(triple);
            case NOT_INNER -> {
                innerNegationAcc.addLast(new RuleBodyElement.EltTriplePattern(triple));
            }
            case GROUP_INNER -> {
                innerGroupAcc.addLast(new RuleBodyElement.EltTriplePattern(triple));
            }
            case DATA -> {
                if ( ! triple.isConcrete() ) {
                    String msg = "Triple must be concrete (no variables): "+triple;
                    profile.getErrorHandler().error(msg, line, column);
                    throw createParseException(msg, line, column);
                }
                data.add(triple);
            }
            default -> {
                throwInternalStateException("Triple emitted in state "+state);
            }
        }
    }

    private void accDataTuple(Tuple tuple, int line, int column) {
        tupleData.add(tuple);
    }

    /**
     *  Un-escape \t, \n and unicode escapes.
     * Use this instead of {@code LangParserLib#unescapeStr} so that the right exception is thrown.
     */
    protected String unescapeString(String s, int line, int column) {
        try {
            return EscapeStr.unescape(s, '\\', false) ;
        } catch (AtlasException ex) {
            String msg = ex.getMessage();
            profile.getErrorHandler().error(msg, line, column);
            throw createParseException(msg, line, column) ;
        }
    }

    // To LangParseBase?
    // langParseBase out of "extra"

    // --- Universal base
    // From QueryParserBase

    protected Node stripSign(Node node) {
        if ( !node.isLiteral() )
            return node;
        String lex = node.getLiteralLexicalForm();
        String lang = node.getLiteralLanguage();
        RDFDatatype dt = node.getLiteralDatatype();

        if ( !lex.startsWith("-") && !lex.startsWith("+") )
            throw new ARQInternalErrorException("Literal does not start with a sign: " + lex);

        lex = lex.substring(1);
        return NodeFactory.createLiteral(lex, lang, dt);
    }

    protected Expr asExpr(Node n) {
        return ExprLib.nodeToExpr(n);
    }

    protected Node preConditionReifier(Node s, Node p, Path path, Node o, int line, int column) {
        if ( p != null )
            return p;
        if ( path instanceof P_Link )
            return ((P_Link)path).getNode();
        throw createParseException("Only simple paths allowed with reifier syntax", line, column);
    }

    // ---- IRIs with resolving
    // IRI(rel)

    protected Expr makeFunction_IRI(Expr expr) {
        return new E_IRI(profile.getBaseURI(), expr);
    }

    protected Expr makeFunction_URI(Expr expr) {
        return new E_URI(profile.getBaseURI(), expr);
    }

    // IRI(base, rel) or IRI(rel, null)
    protected Expr makeFunction_IRI(Expr expr1, Expr expr2) {
        if ( expr2 == null )
            return makeFunction_IRI(expr1);
        return new E_IRI2(expr1, profile.getBaseURI(), expr2);
    }

    protected Expr makeFunction_URI(Expr expr1, Expr expr2) {
        if ( expr2 == null )
            return makeFunction_URI(expr1);
        return new E_URI2(expr1, profile.getBaseURI(), expr2);
    }

   // Create a E_BNode function.
    protected Expr makeFunction_BNode() {
        return E_BNode.create();
    }

    protected Expr makeFunction_BNode(Expr expr) {
        return E_BNode.create(expr);
    }

    // ---- Literals
    // Strings, lang strings, dirlang strings, and datatyped literals.

    protected Node createLiteralString(String lexicalForm, int line, int column) {
        return NodeFactory.createLiteralString(lexicalForm);
    }

    protected Node createLiteralDT(String lexicalForm, String datatypeURI, int line, int column) {
        // Can't have type and lang tag in parsing.
        return createLiteralAny(lexicalForm, null, null, datatypeURI, line, column);
    }

    protected Node createLiteralLang(String lexicalForm, String langTagDir, int line, int column) {
        // Can't have type and lang tag in parsing.
        return createLiteralAny(lexicalForm, langTagDir, null, null, line, column);
    }

    /**
     * Create a literal, given all possible component parts.
     */
    private Node createLiteralAny(String lexicalForm, String langTag, String textDirStr, String datatypeURI, int line, int column) {
        Node n = null;
        // Can't have type and lang tag in parsing.
        if ( datatypeURI != null ) {
            if ( langTag != null || textDirStr != null )
                throw new ARQInternalErrorException("Datatype with lang/langDir");
            RDFDatatype dType = TypeMapper.getInstance().getSafeTypeByName(datatypeURI);
            n = NodeFactory.createLiteralDT(lexicalForm, dType);
            return n;
        }

        // datatypeURI is null
        if ( langTag == null && textDirStr == null )
            return NodeFactory.createLiteralString(lexicalForm);

         // Strip '@'
        langTag = langTag.substring(1);

        // See if we split langTag into language tag and base direction.
        String textDirStr2 = textDirStr;
        String langTag2 = langTag;
        if ( textDirStr == null ) {
            int idx = langTag.indexOf("--");
            if ( idx >= 0 ) {
                textDirStr2 = langTag.substring(idx+2);
                langTag2 = langTag.substring(0, idx);
            }
        }

        if ( langTag2 != null && textDirStr2 != null ) {
            if ( ! TextDirection.isValid(textDirStr2) )
                throw createParseException("Illegal base direction: '"+textDirStr2+"'", line, column);
            return NodeFactory.createLiteralDirLang(lexicalForm, langTag2, textDirStr2);
        }
        // langTag != null, textDirStr == null.
        return NodeFactory.createLiteralLang(lexicalForm, langTag2);
    }
}
