package featurecat.lizzie.gui;

import featurecat.lizzie.Lizzie;
import featurecat.lizzie.analysis.Branch;
import featurecat.lizzie.rules.Board;
import featurecat.lizzie.rules.BoardData;
import java.util.List;
import java.util.Optional;

/** The mouse is over a suggestion with these moves, and any click is on this point. */
public final class SelectedSuggestionRenderer extends BoardRenderer {
  private final List<String> moves;
  private final int[] point;

  public SelectedSuggestionRenderer(List<String> moves, int[] point) {
    super(false);
    this.moves = moves;
    this.point = point;
  }

  @Override
  Optional<VariationPreviewState.Selection> applicationSelection() {
    BoardData data = Lizzie.board.getData();
    Branch.Position position =
        new Branch.Position(
            Board.boardWidth, Board.boardHeight, data, data.stones, data.blackToPlay);
    Branch.Input input =
        new Branch.Input(position, moves, null, moves.size(), false, false);
    return Optional.of(new VariationPreviewState.Selection(null, moves.get(0), input, 0));
  }

  @Override
  public Optional<int[]> convertScreenToCoordinates(int x, int y) {
    return Optional.of(point.clone());
  }
}
